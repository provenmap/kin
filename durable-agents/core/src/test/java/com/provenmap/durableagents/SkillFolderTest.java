package com.provenmap.durableagents;

import com.provenmap.durableagents.approval.ApprovalMode;
import com.provenmap.durableagents.hook.HookDecision;
import com.provenmap.durableagents.hook.Hooks;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.skill.Skill;
import com.provenmap.durableagents.skill.SkillFolder;
import com.provenmap.durableagents.skill.SkillTestKit;
import com.provenmap.durableagents.skill.SkillTestKit.Expectation;
import com.provenmap.durableagents.skill.SkillTestKit.Outcome;
import com.provenmap.durableagents.skill.SkillTestKit.Scenario;
import com.provenmap.durableagents.approval.ApprovalRule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SkillFolderTest {

    @Test
    void aSkillFolderOnTheClassPathReadsIntoASkill() {
        Skill s = SkillFolder.fromClasspath("skills/refund-desk");
        assertThat(s.id()).isEqualTo("refund-desk");
        assertThat(s.version()).isEqualTo("2");
        assertThat(s.description()).startsWith("Refund rules");
        assertThat(s.loading()).isEqualTo(Skill.Loading.ALWAYS);
        assertThat(s.instructions().get(0).text()).startsWith("Refund only delivered orders.");
        assertThat(s.defaults().path("limit").asInt()).isEqualTo(100);
        assertThat(s.defaults().path("currency").asText()).isEqualTo("EUR");
        assertThat(s.tools()).extracting(g -> g.tool()).containsExactly("lookup_order", "issue_refund");
        ApprovalRule rule = s.tools().get(1).approval();
        assertThat(rule.mode()).isEqualTo(ApprovalMode.ASK_ABOVE_LIMIT);
        assertThat(rule.condition()).isEqualTo("args.amount > settings.limit");
        assertThat(rule.timeout()).isEqualTo(Duration.ofHours(4));
        assertThat(rule.escalateTo()).isEqualTo("finance-leads");
        // Text files are resources; the script is not, and the tests folder is not.
        assertThat(s.resources()).containsOnlyKeys("reference/rules.md");
        assertThat(s.resources().get("reference/rules.md")).contains("damaged item");
    }

    @Test
    void scriptsAreSkippedAndSaidSo(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("s");
        Files.createDirectories(f.resolve("bin"));
        Files.writeString(f.resolve("SKILL.md"), "---\nname: s\nloading: on-demand\n---\nDo the thing.\n");
        Files.writeString(f.resolve("bin/run.py"), "print('never')");
        Files.writeString(f.resolve("notes.txt"), "a note");
        Files.write(f.resolve("data.json"), new byte[]{(byte) 0xff, (byte) 0xfe, 0x00});
        Path outside = dir.resolve("secret.txt");
        Files.writeString(outside, "outside the folder");
        Files.createSymbolicLink(f.resolve("linked.txt"), outside);
        SkillFolder.Read r = SkillFolder.readWithReport(f);
        assertThat(r.skill().loading()).isEqualTo(Skill.Loading.ON_DEMAND);
        assertThat(r.skill().resources()).containsOnlyKeys("notes.txt");
        assertThat(r.skipped()).anyMatch(x -> x.startsWith("bin/run.py") && x.contains("never run"))
                .anyMatch(x -> x.startsWith("data.json") && x.contains("UTF-8"))
                .anyMatch(x -> x.startsWith("linked.txt") && x.contains("outside"));
    }

    @Test
    void aBadFolderIsRefusedWithEveryProblem(@TempDir Path dir) throws Exception {
        assertThatThrownBy(() -> SkillFolder.read(dir)).hasMessageContaining("no SKILL.md");
        Files.writeString(dir.resolve("SKILL.md"), """
                ---
                description: no name
                loading: sometimes
                settings:
                  limit: { type: number, default: "high" }
                tools:
                  - name: issue_refund
                    approval: above
                  - name: wipe
                    approval: maybe
                ---
                """);
        assertThatThrownBy(() -> SkillFolder.read(dir))
                .isInstanceOf(SkillFolder.InvalidSkillException.class)
                .satisfies(e -> assertThat(((SkillFolder.InvalidSkillException) e).problems()).contains(
                        "the front matter needs a name (or id)",
                        "SKILL.md has no instructions after the front matter",
                        "loading must be always or on-demand, not sometimes",
                        "setting limit is a number but its default is a string",
                        "tool issue_refund asks above a limit but has no condition",
                        "tool issue_refund asks for approval but names no role",
                        "tool wipe: approval must be never, always, above or propose-only, not maybe"));
        Files.writeString(dir.resolve("SKILL.md"), "Just text, no front matter.");
        assertThatThrownBy(() -> SkillFolder.read(dir)).hasMessageContaining("must start with front matter");
    }

    @Test
    void theKitRendersTheInstructionsAndRunsTheFoldersScenarios() {
        Skill s = SkillFolder.fromClasspath("skills/refund-desk");
        SkillTestKit kit = SkillTestKit.of(s);
        assertThat(kit.problems()).isEmpty();
        assertThat(kit.prompt()).contains("Refunds above 100 EUR need finance.");
        assertThat(kit.settings(Json.object().put("limit", 250)).prompt()).contains("above 250 EUR");
        assertThat(kit.resource("reference/rules.md")).contains("late delivery");

        Path tests = Path.of("src/test/resources/skills/refund-desk/tests");
        List<Scenario> scenarios = SkillTestKit.scenarios(tests);
        assertThat(scenarios).extracting(Scenario::name).containsExactly("default limit", "a lower limit set in the policy");
        SkillTestKit.Report report = kit.run(scenarios).assertPassed();
        assertThat(report.lines()).hasSize(5);

        // A wrong expectation fails with a line that says what happened.
        SkillTestKit.Report wrong = kit.run(List.of(Scenario.of("wrong",
                new Expectation("issue_refund", Json.object().put("amount", 500), Outcome.RUNS, null))));
        assertThat(wrong.passed()).isFalse();
        assertThatThrownBy(wrong::assertPassed).hasMessageContaining("wrong: issue_refund {\"amount\":500} expected runs, got asks finance")
                .hasMessageContaining("args.amount > settings.limit is true");
    }

    @Test
    void theKitRunsBeforeToolCallHooksAheadOfTheRule() {
        Skill s = Skill.builder("guarded", "1")
                .description("Refunds with guards")
                .instructions("Refund up to {{settings.limit}}; mind {{settings.missing}}.")
                .setting("limit", "number", 100)
                .tool("issue_refund", ApprovalRule.above("args.amount > settings.limit", "finance"))
                .tool("wipe", ApprovalRule.above("args.( >", "ops"))
                .tool("archive", ApprovalRule.always(null))
                .hook(Hooks.beforeToolCall("no-huge", (ctx, tool, args) -> args.path("amount").asInt() > 1000
                        ? HookDecision.deny("Refunds over 1000 are not allowed") : HookDecision.proceed()))
                .hook(Hooks.beforeToolCall("cap", (ctx, tool, args) -> args.path("amount").asInt() > 150
                        ? HookDecision.replace(Json.object().put("amount", 150), "Capped") : HookDecision.proceed()))
                .hook(Hooks.beforeToolCall("vip", (ctx, tool, args) -> args.path("vip").asBoolean()
                        ? HookDecision.ask("vip-desk", "VIP refunds go to the VIP desk") : HookDecision.proceed()))
                .build();
        SkillTestKit kit = SkillTestKit.of(s);
        assertThat(kit.problems()).anyMatch(p -> p.contains("settings.missing"))
                .anyMatch(p -> p.startsWith("tool wipe: the condition does not parse"))
                .anyMatch(p -> p.equals("tool archive asks for approval but names no role"));

        assertThat(kit.call("issue_refund", Json.object().put("amount", 5000)).outcome()).isEqualTo(Outcome.DENIED);
        SkillTestKit.CallResult capped = kit.call("issue_refund", Json.object().put("amount", 400));
        assertThat(capped.args().path("amount").asInt()).isEqualTo(150);
        assertThat(capped.outcome()).isEqualTo(Outcome.ASKS);
        assertThat(capped.notes()).contains("hook cap: replace (Capped)");
        // With the limit raised, the capped amount runs.
        assertThat(kit.settings(Json.object().put("limit", 200)).call("issue_refund", Json.object().put("amount", 400)).outcome())
                .isEqualTo(Outcome.RUNS);
        SkillTestKit.CallResult vip = kit.call("issue_refund", Json.object().put("amount", 10).put("vip", true));
        assertThat(vip.outcome()).isEqualTo(Outcome.ASKS);
        assertThat(vip.role()).isEqualTo("vip-desk");
    }
}
