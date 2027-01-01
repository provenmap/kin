package com.provenmap.kin;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.agent.AskOptions;
import com.provenmap.kin.agent.Budget;
import com.provenmap.kin.agent.TurnResult;
import com.provenmap.kin.agent.internal.SessionEvent;
import com.provenmap.kin.approval.ApprovalRule;
import com.provenmap.kin.approval.Decision;
import com.provenmap.kin.hook.AgentHook;
import com.provenmap.kin.hook.DeclarativeHook;
import com.provenmap.kin.hook.HookContext;
import com.provenmap.kin.hook.HookDecision;
import com.provenmap.kin.hook.HookPoint;
import com.provenmap.kin.hook.Hooks;
import com.provenmap.kin.inbox.PendingTask;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ModelException;
import com.provenmap.kin.model.ModelGateway;
import com.provenmap.kin.model.ModelRequest;
import com.provenmap.kin.model.ModelResponse;
import com.provenmap.kin.model.PriceTable;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.model.ToolSpec;
import com.provenmap.kin.payload.InMemoryPayloadStore;
import com.provenmap.kin.replay.Replay;
import com.provenmap.kin.replay.ReplayOptions;
import com.provenmap.kin.replay.ReplayReport;
import com.provenmap.kin.skill.AgentProfile;
import com.provenmap.kin.skill.DefinitionResolver;
import com.provenmap.kin.skill.ResolvedSkill;
import com.provenmap.kin.skill.Skill;
import com.provenmap.kin.skill.SkillRef;
import com.provenmap.kin.skill.SkillRegistry;
import com.provenmap.kin.tool.Tool;
import com.provenmap.kin.tool.ToolDescriptor;
import com.provenmap.kin.tool.ToolInvocation;
import com.provenmap.kin.tool.ToolRegistry;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.persistence.testkit.javadsl.PersistenceTestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static com.provenmap.kin.TestSupport.await;
import static com.provenmap.kin.TestSupport.waitUntil;
import static com.provenmap.kin.model.ScriptedModelGateway.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SkillsTest {

    static ActorTestKit kit;
    static Kin runtime;
    static PersistenceTestKit journal;
    static final Map<String, ModelGateway> models = new ConcurrentHashMap<>();
    static final List<JsonNode> refundsIssued = new CopyOnWriteArrayList<>();
    static final AtomicInteger turnsEnded = new AtomicInteger();

    /** A tool that records its arguments and answers with them. */
    record EchoTool(String name, boolean readOnly, Function<JsonNode, JsonNode> answer) implements Tool {
        @Override
        public ToolDescriptor descriptor() {
            return new ToolDescriptor(name, "Test tool " + name, Json.parse("{\"type\":\"object\"}"), null, readOnly, true, null);
        }

        @Override
        public CompletionStage<JsonNode> invoke(ToolInvocation invocation) {
            return CompletableFuture.completedFuture(answer.apply(invocation.arguments()));
        }
    }

    static final Skill ORDERS = Skill.builder("orders", "1")
            .description("Looks up orders")
            .section("orders", "Orders", "Look the order up before you answer.")
            .tool("lookup_order")
            .build();
    static final Skill REFUNDS = Skill.builder("refunds", "1")
            .description("Issues refunds")
            .section("refunds", "Refunds", "Refund up to {{settings.limit}} without asking.")
            .setting("limit", "number", 100)
            .tool("issue_refund", ApprovalRule.above("args.amount > settings.limit", "finance"))
            .build();
    static final Skill ESCALATION = Skill.builder("escalation", "1")
            .description("How to escalate an angry customer")
            .section("escalation", "Escalation", "Page the duty manager with page_manager.")
            .tool("page_manager")
            .resource("contacts", "Duty manager: extension 100")
            .onDemand()
            .build();

    @BeforeAll
    static void start() {
        kit = TestSupport.testKit();
        journal = PersistenceTestKit.create(kit.system());
        ModelGateway router = (req, listener) -> {
            ModelGateway g = models.get(req.model());
            if (g == null) return CompletableFuture.failedFuture(new ModelException(ModelException.Kind.UNKNOWN_MODEL, req.model()));
            return g.call(req, listener);
        };
        ToolRegistry tools = new ToolRegistry()
                .register(new EchoTool("lookup_order", true, a -> Json.object().put("order", a.path("id").asText()).put("status", "shipped")))
                .register(new EchoTool("issue_refund", false, a -> {
                    refundsIssued.add(a);
                    return Json.object().put("refunded", a.path("amount").asInt());
                }))
                .register(new EchoTool("customer_profile", true, a -> Json.object().put("name", "Ana").put("email", "ana@example.com")))
                .register(new EchoTool("page_manager", false, a -> Json.object().put("paged", true)));
        Kin.Builder b = Kin.builder(kit.system())
                .modelGateway(router)
                .payloadStore(new InMemoryPayloadStore())
                .tools(tools)
                .prices(PriceTable.free())
                .skill(ORDERS).skill(REFUNDS).skill(ESCALATION)
                .profile(AgentProfile.builder("base", "1")
                        .systemPrompt("base-prompt", "1", "You are a support agent.")
                        .model("support", null)
                        .skill("orders")
                        .hook(Hooks.turnEnd("count-turns", (ctx, r) -> turnsEnded.incrementAndGet()))
                        .build())
                .profile(AgentProfile.builder("support", "1")
                        .extend("base")
                        .skill(SkillRef.of("refunds").asRequired())
                        .build());
        b.agent(AgentDefinition.builder("helper", "1").extend("support").build());
        b.agent(def("loader").skill("escalation").build());
        b.agent(def("denier").tool("issue_refund")
                .hook(Hooks.beforeToolCall("no-big-refunds", (ctx, tool, args) -> args.path("amount").asInt() > 1000
                        ? HookDecision.deny("Refunds over 1000 are not allowed") : HookDecision.proceed()))
                .build());
        b.agent(def("capper").tool("issue_refund")
                .hook(Hooks.beforeToolCall("cap-refunds", (ctx, tool, args) -> args.path("amount").asInt() > 50
                        ? HookDecision.replace(Json.object().put("amount", 50), "Capped at 50") : HookDecision.proceed()))
                .build());
        b.agent(def("asker").tool("issue_refund")
                .hook(Hooks.beforeToolCall("ask-ops", (ctx, tool, args) -> HookDecision.ask("ops", "Every refund needs ops")))
                .build());
        b.agent(def("redactor").tool("customer_profile")
                .hook(DeclarativeHook.parse(Json.parse("""
                        {"id":"no-emails","point":"AFTER_TOOL_CALL","tools":["customer_profile"],"action":"REDACT","path":"email"}""")))
                .build());
        b.agent(def("gatekeeper")
                .hook(Hooks.turnStart("no-secrets", (ctx, in) -> in.asText("").contains("password")
                        ? HookDecision.refuse("Inputs may not contain passwords") : HookDecision.proceed()))
                .build());
        b.agent(def("masker")
                .hook(Hooks.turnStart("mask-input", (ctx, in) -> HookDecision.replace(Json.text("masked"), "Masked")))
                .build());
        b.agent(def("contexter")
                .hook(Hooks.beforeModelCall("today", (ctx, req) -> HookDecision.addContext("Today is 2026-12-19.")))
                .build());
        b.agent(def("reviewer")
                .hook(Hooks.beforeOutput("no-guarantees", (ctx, out) -> out.path("text").asText("").contains("guarantee")
                        ? HookDecision.reject("Do not promise guarantees") : HookDecision.proceed()))
                .build());
        b.agent(def("slowclosed").tool("issue_refund").hook(slowHook("slow-before", HookPoint.BEFORE_TOOL_CALL)).build());
        b.agent(def("slowopen").tool("lookup_order").hook(slowHook("slow-after", HookPoint.AFTER_TOOL_CALL)).build());
        b.agent(def("declared").skill("refunds")
                .hook(DeclarativeHook.parse(Json.parse("""
                        {"id":"vip-ask","point":"BEFORE_TOOL_CALL","tools":["issue_refund"],"when":"args.vip = true",
                         "action":"ASK","role":"vip-desk","message":"VIP refunds go to the VIP desk"}""")))
                .build());
        b.agent(def("plain").tool("issue_refund").build());
        b.agent(def("thresholds").skill("refunds").build());
        b.skill(com.provenmap.kin.skill.SkillFolder.fromClasspath("skills/refund-desk"));
        b.agent(def("desk").skill("refund-desk").build());
        runtime = b.start();
    }

    static AgentDefinition.Builder def(String type) {
        return AgentDefinition.builder(type, "1").systemPrompt(type + "-prompt", "1", "You are the " + type + " agent.").model(type);
    }

    /** A hook that never answers within its 200 ms timeout. */
    static AgentHook slowHook(String id, HookPoint point) {
        return new AgentHook() {
            public String id() { return id; }
            public Set<HookPoint> points() { return Set.of(point); }
            public Duration timeout() { return Duration.ofMillis(200); }
            public CompletionStage<HookDecision> beforeToolCall(HookContext c, String t, JsonNode a) { return new CompletableFuture<>(); }
            public CompletionStage<HookDecision> afterToolCall(HookContext c, String t, JsonNode a, JsonNode r) { return new CompletableFuture<>(); }
        };
    }

    @AfterAll
    static void stop() {
        kit.shutdownTestKit();
    }

    static void script(String model, Function<ModelRequest, ModelResponse> script) {
        models.put(model, new ScriptedModelGateway(script));
    }

    static List<Object> events(String type, String sessionId) {
        return journal.persistedInStorage(Replay.PersistenceIds.session(type, sessionId));
    }

    static <T> List<T> ofType(List<Object> events, Class<T> type) {
        return events.stream().filter(type::isInstance).map(type::cast).toList();
    }

    static String system(ModelRequest r) {
        return r.messages().get(0).content();
    }

    // ------------------------------------------------------------------------------------------------
    // Resolution
    // ------------------------------------------------------------------------------------------------

    static SkillRegistry registry() {
        return new SkillRegistry().register(ORDERS).register(REFUNDS).register(ESCALATION);
    }

    @Test
    void profilesAndSkillsResolveIntoOneDefinition() {
        AgentDefinition d = runtime.services().agents.get("helper", "1").orElseThrow();
        assertThat(d.prompt().text()).isEqualTo("You are a support agent.");
        assertThat(d.model().primary()).isEqualTo("support");
        assertThat(d.skillSet()).containsExactly("orders@1", "refunds@1");
        assertThat(d.grant("lookup_order")).isPresent();
        assertThat(d.grant("issue_refund")).isPresent();
        assertThat(d.origins().get("tool:issue_refund")).contains("skill refunds");
        assertThat(d.sections()).extracting(s -> s.id()).contains("orders", "refunds");
    }

    @Test
    void aDiamondOfProfilesAppliesEachProfileOnce() {
        SkillRegistry reg = registry()
                .register(AgentProfile.builder("root", "1").systemPrompt("p", "1", "root").skill("orders").build())
                .register(AgentProfile.builder("left", "1").extend("root").instructions("left", "Left.").build())
                .register(AgentProfile.builder("right", "1").extend("root").instructions("right", "Right.").build());
        AgentDefinition d = DefinitionResolver.resolve(AgentDefinition.builder("d", "1").model("m")
                .extend("left").extend("right").build(), reg);
        assertThat(d.sections()).extracting(s -> s.id()).containsExactly("left", "right", "orders");
        assertThat(d.skillSet()).containsExactly("orders@1");
    }

    @Test
    void aRequiredSkillCannotBeRemoved() {
        SkillRegistry reg = registry()
                .register(AgentProfile.builder("strict", "1").systemPrompt("p", "1", "x").skill(SkillRef.of("refunds").asRequired()).build());
        assertThatThrownBy(() -> DefinitionResolver.resolve(AgentDefinition.builder("d", "1").model("m")
                .extend("strict").skill(SkillRef.remove("refunds")).build(), reg))
                .isInstanceOf(DefinitionResolver.ResolutionException.class)
                .hasMessageContaining("refunds");
        // Without the required mark, removal works.
        reg.register(AgentProfile.builder("loose", "1").systemPrompt("p", "1", "x").skill("refunds").build());
        AgentDefinition d = DefinitionResolver.resolve(AgentDefinition.builder("d", "1").model("m")
                .extend("loose").skill(SkillRef.remove("refunds")).build(), reg);
        assertThat(d.skillSet()).isEmpty();
    }

    @Test
    void aMoreSpecificLevelCanTightenARuleButNotLoosenIt() {
        SkillRegistry reg = registry()
                .register(AgentProfile.builder("ops", "1").systemPrompt("p", "1", "x")
                        .tool("issue_refund", ApprovalRule.always("ops")).build())
                .register(AgentProfile.builder("flexible", "1").systemPrompt("p", "1", "x")
                        .tool("issue_refund", ApprovalRule.always("ops")).allowLoosening("issue_refund").build());
        AgentDefinition strict = DefinitionResolver.resolve(AgentDefinition.builder("d", "1").model("m")
                .extend("ops").tool("issue_refund", ApprovalRule.never()).build(), reg);
        assertThat(strict.grant("issue_refund").orElseThrow().approval().mode())
                .isEqualTo(ApprovalRule.always("ops").mode());
        AgentDefinition loosened = DefinitionResolver.resolve(AgentDefinition.builder("d", "1").model("m")
                .extend("flexible").tool("issue_refund", ApprovalRule.never()).build(), reg);
        assertThat(loosened.grant("issue_refund").orElseThrow().approval().mode())
                .isEqualTo(ApprovalRule.never().mode());
    }

    @Test
    void theLowestBudgetWinsAndAPinnedModelCannotChange() {
        SkillRegistry reg = registry()
                .register(AgentProfile.builder("capped", "1").systemPrompt("p", "1", "x").model("big", null).pin("model")
                        .budget(Budget.unlimited().perCall(1000, null)).build());
        AgentDefinition d = DefinitionResolver.resolve(AgentDefinition.builder("d", "1")
                .extend("capped").budget(Budget.unlimited().perCall(5000, null)).build(), reg);
        assertThat(d.budget().maxTokensPerCall()).isEqualTo(1000);
        assertThat(d.model().primary()).isEqualTo("big");
        assertThatThrownBy(() -> DefinitionResolver.resolve(AgentDefinition.builder("d", "1")
                .extend("capped").model("small").build(), reg))
                .hasMessageContaining("pinned");
    }

    @Test
    void anUnknownSkillOrProfileFailsWithEveryProblemListed() {
        assertThatThrownBy(() -> DefinitionResolver.resolve(AgentDefinition.builder("d", "1").model("m")
                .extend("nope").skill("missing").build(), registry()))
                .isInstanceOf(DefinitionResolver.ResolutionException.class)
                .hasMessageContaining("nope")
                .hasMessageContaining("missing");
    }

    // ------------------------------------------------------------------------------------------------
    // Skills at run time
    // ------------------------------------------------------------------------------------------------

    @Test
    void skillInstructionsJoinThePromptWithTheirSettingsAndTheTurnRecordsTheSkills() {
        CopyOnWriteArrayList<ModelRequest> seen = new CopyOnWriteArrayList<>();
        script("support", r -> {
            seen.add(r);
            return reply(r, "ok");
        });
        int ended = turnsEnded.get();
        await(runtime.agents().ask("helper", "h1", "hi"));
        String sys = system(seen.get(0));
        assertThat(sys).startsWith("You are a support agent.")
                .contains("## Orders").contains("Refund up to 100 without asking.");
        assertThat(seen.get(0).tools()).extracting(ToolSpec::name).contains("lookup_order", "issue_refund");
        SessionEvent.TurnStarted ts = ofType(events("helper", "h1"), SessionEvent.TurnStarted.class).get(0);
        assertThat(ts.skills()).containsExactly("orders@1", "refunds@1");
        waitUntil(Duration.ofSeconds(5), () -> turnsEnded.get() > ended);
    }

    @Test
    void runtimeSettingsOverrideTheSkillDefaultsInPromptsAndApprovalRules() {
        CopyOnWriteArrayList<ModelRequest> seen = new CopyOnWriteArrayList<>();
        runtime.services().skillSettings = (agent, skill) -> "declared".equals(agent) && "refunds".equals(skill)
                ? Json.object().put("limit", 500) : null;
        try {
            script("declared", r -> {
                seen.add(r);
                return hasToolResult(r, "issue_refund") ? reply(r, "done")
                        : callTool(r, "", "issue_refund", Map.of("amount", 300));
            });
            TurnResult r = await(runtime.agents().ask("declared", "set-1", "refund 300"));
            // 300 is under the overridden limit of 500, so no one is asked.
            assertThat(r.text()).isEqualTo("done");
            assertThat(system(seen.get(0))).contains("Refund up to 500 without asking.");
        } finally {
            runtime.services().skillSettings = com.provenmap.kin.skill.SkillSettingsSource.NONE;
        }
    }

    @Test
    void anOnDemandSkillIsOfferedThenLoadedWithItsToolsAndResources() {
        CopyOnWriteArrayList<ModelRequest> seen = new CopyOnWriteArrayList<>();
        script("loader", r -> {
            seen.add(r);
            if (hasToolResult(r, "page_manager")) return reply(r, "Paged.");
            if (hasToolResult(r, "read_skill_resource")) return callTool(r, "", "page_manager", Map.of());
            if (hasToolResult(r, "use_skill")) return callTool(r, "", "read_skill_resource", Map.of("skill", "escalation", "name", "contacts"));
            return callTool(r, "", "use_skill", Map.of("skill", "escalation"));
        });
        TurnResult r = await(runtime.agents().ask("loader", "od-1", "The customer is furious"));
        assertThat(r.text()).isEqualTo("Paged.");
        ModelRequest first = seen.get(0);
        assertThat(system(first)).contains("escalation: How to escalate").doesNotContain("Page the duty manager");
        assertThat(first.tools()).extracting(ToolSpec::name).contains("use_skill").doesNotContain("page_manager");
        ModelRequest second = seen.get(1);
        assertThat(system(second)).contains("Page the duty manager");
        assertThat(second.tools()).extracting(ToolSpec::name).contains("page_manager", "read_skill_resource")
                .doesNotContain("use_skill");
        assertThat(toolResult(seen.get(2), "read_skill_resource")).contains("extension 100");
    }

    @Test
    void aSkillReadFromAFolderRunsInAnAgentAndTheKitComparesANewSettingWithRecordedCalls() {
        script("desk", r -> {
            if (hasToolResult(r, "issue_refund")) return reply(r, "refunded");
            String asked = r.messages().get(r.messages().size() - 1).content();
            return callTool(r, "", "issue_refund", Map.of("amount", Integer.parseInt(asked.replaceAll("\\D", ""))));
        });
        CopyOnWriteArrayList<ModelRequest> seen = new CopyOnWriteArrayList<>();
        ModelGateway desk = models.get("desk");
        models.put("desk", (req, l) -> { seen.add(req); return desk.call(req, l); });
        // 40 is under the folder's default limit of 100 and runs; 300 waits for finance.
        assertThat(await(runtime.agents().ask("desk", "desk-1", "refund 40")).text()).isEqualTo("refunded");
        assertThat(system(seen.get(0))).contains("Refunds above 100 EUR need finance.");
        CompletionStage<TurnResult> big = runtime.agents().ask("desk", "desk-2", "refund 300");
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.tasks().pending("finance")).stream()
                .anyMatch(t -> t.task().source().contains("desk")));
        PendingTask t = await(runtime.tasks().pending("finance")).stream()
                .filter(x -> x.task().source().contains("desk")).findFirst().orElseThrow();
        await(runtime.tasks().decide(t.task().taskId(), Decision.approve("fin-1")));
        assertThat(await(big).text()).isEqualTo("refunded");

        // Would a limit of 30 have changed anything? The 40 refund would have asked; the 300 one asked anyway.
        com.provenmap.kin.skill.SkillTestKit kit = com.provenmap.kin.skill.SkillTestKit
                .of(runtime.services().skills.skill("refund-desk", "2").orElseThrow())
                .settings(Json.object().put("limit", 30));
        var calls = await(kit.recorded(runtime, "desk", null, List.of("desk-1", "desk-2"), 10));
        assertThat(calls).extracting(c -> c.args().path("amount").asInt()).containsExactlyInAnyOrder(40, 300);
        assertThat(calls).filteredOn(c -> c.args().path("amount").asInt() == 300).allMatch(c -> c.asked());
        var cmp = kit.compare(calls);
        assertThat(cmp.calls()).isEqualTo(2);
        assertThat(cmp.same()).isEqualTo(1);
        assertThat(cmp.differences()).singleElement().satisfies(d -> {
            assertThat(d.call().sessionId()).isEqualTo("desk-1");
            assertThat(d.call().asked()).isFalse();
            assertThat(d.now().outcome()).isEqualTo(com.provenmap.kin.skill.SkillTestKit.Outcome.ASKS);
        });
    }

    // ------------------------------------------------------------------------------------------------
    // Hooks
    // ------------------------------------------------------------------------------------------------

    @Test
    void aBeforeToolCallHookDeniesAndTheModelSeesWhy() {
        script("denier", r -> hasToolResult(r, "issue_refund")
                ? reply(r, "Tool said: " + toolResult(r, "issue_refund"))
                : callTool(r, "", "issue_refund", Map.of("amount", 5000)));
        int before = refundsIssued.size();
        TurnResult r = await(runtime.agents().ask("denier", "d1", "refund 5000"));
        assertThat(r.text()).contains("Refunds over 1000 are not allowed");
        assertThat(refundsIssued).hasSize(before);
        SessionEvent.HookApplied h = ofType(events("denier", "d1"), SessionEvent.HookApplied.class).get(0);
        assertThat(h.hookId()).isEqualTo("no-big-refunds");
        assertThat(h.decision()).isEqualTo("DENY");
        assertThat(h.point()).isEqualTo("BEFORE_TOOL_CALL");
    }

    @Test
    void aBeforeToolCallHookChangesTheArgumentsAndRecordsBothVersions() {
        script("capper", r -> hasToolResult(r, "issue_refund") ? reply(r, toolResult(r, "issue_refund"))
                : callTool(r, "", "issue_refund", Map.of("amount", 80)));
        TurnResult r = await(runtime.agents().ask("capper", "c1", "refund 80"));
        assertThat(r.text()).contains("50");
        SessionEvent.HookApplied h = ofType(events("capper", "c1"), SessionEvent.HookApplied.class).get(0);
        assertThat(h.decision()).isEqualTo("REPLACE");
        assertThat(h.beforeRef()).isNotNull();
        assertThat(h.afterRef()).isNotNull().isNotEqualTo(h.beforeRef());
    }

    @Test
    void aHookCanAskAPersonAndTheApprovedCallUsesTheHookArguments() {
        script("asker", r -> hasToolResult(r, "issue_refund") ? reply(r, "refunded")
                : callTool(r, "", "issue_refund", Map.of("amount", 7)));
        CompletionStage<TurnResult> f = runtime.agents().ask("asker", "a1", "refund 7");
        waitUntil(Duration.ofSeconds(5), () -> !await(runtime.tasks().pending("ops")).isEmpty());
        PendingTask task = await(runtime.tasks().pending("ops")).get(0);
        assertThat(await(runtime.tasks().decide(task.task().taskId(), Decision.approve("ops-1"))).accepted()).isTrue();
        assertThat(await(f).text()).isEqualTo("refunded");
    }

    @Test
    void aDeclarativeHookAsksWhenItsConditionHolds() {
        script("declared", r -> hasToolResult(r, "issue_refund") ? reply(r, "vip done")
                : callTool(r, "", "issue_refund", Map.of("amount", 5, "vip", true)));
        CompletionStage<TurnResult> f = runtime.agents().ask("declared", "v1", "vip refund");
        waitUntil(Duration.ofSeconds(5), () -> !await(runtime.tasks().pending("vip-desk")).isEmpty());
        PendingTask task = await(runtime.tasks().pending("vip-desk")).get(0);
        await(runtime.tasks().decide(task.task().taskId(), Decision.approve("vip-1")));
        assertThat(await(f).text()).isEqualTo("vip done");
    }

    @Test
    void anAfterToolCallHookRedactsTheResultBeforeTheModelSeesIt() {
        CopyOnWriteArrayList<ModelRequest> seen = new CopyOnWriteArrayList<>();
        script("redactor", r -> {
            seen.add(r);
            return hasToolResult(r, "customer_profile") ? reply(r, "ok") : callTool(r, "", "customer_profile", Map.of());
        });
        await(runtime.agents().ask("redactor", "r1", "who is it"));
        String result = toolResult(seen.get(1), "customer_profile");
        assertThat(result).contains("Ana").doesNotContain("ana@example.com");
        SessionEvent.HookApplied h = ofType(events("redactor", "r1"), SessionEvent.HookApplied.class).get(0);
        assertThat(h.point()).isEqualTo("AFTER_TOOL_CALL");
        assertThat(h.decision()).isEqualTo("REPLACE");
    }

    @Test
    void erasingASubjectRemovesWhatAHookReplacedAndWhatItPutInItsPlace() {
        script("masker", r -> reply(r, "ok"));
        script("capper", r -> hasToolResult(r, "issue_refund") ? reply(r, "ok")
                : callTool(r, "", "issue_refund", Map.of("amount", 80)));
        script("redactor", r -> hasToolResult(r, "customer_profile") ? reply(r, "ok")
                : callTool(r, "", "customer_profile", Map.of()));
        // One agent for each hook point that can replace something: the input, the arguments and the result.
        for (String agent : List.of("masker", "capper", "redactor")) {
            String subject = "erase-" + agent;
            await(runtime.agents().ask(agent, "er1", Json.text("I am Ana"), AskOptions.defaults().subject(subject)));
            SessionEvent.HookApplied h = ofType(events(agent, "er1"), SessionEvent.HookApplied.class).get(0);
            assertThat(h.decision()).as(agent).isEqualTo("REPLACE");
            List<String> refs = List.of(h.beforeRef(), h.afterRef());
            assertThat(await(runtime.services().payloads.getAll(refs))).as(agent).hasSize(2);

            await(runtime.erase(subject));
            assertThat(await(runtime.services().payloads.getAll(refs))).as(agent + " after the erasure").isEmpty();
        }
    }

    @Test
    void aTurnStartHookRefusesATurnBeforeAnythingIsRecorded() {
        TurnResult r = await(runtime.agents().ask("gatekeeper", "g1", "my password is hunter2"));
        assertThat(r.status()).isEqualTo(TurnResult.Status.FAILED);
        assertThat(r.failureKind()).isEqualTo("HOOK");
        assertThat(ofType(events("gatekeeper", "g1"), SessionEvent.TurnStarted.class)).isEmpty();
    }

    @Test
    void aBeforeModelCallHookAddsContext() {
        CopyOnWriteArrayList<ModelRequest> seen = new CopyOnWriteArrayList<>();
        script("contexter", r -> {
            seen.add(r);
            return reply(r, "ok");
        });
        await(runtime.agents().ask("contexter", "x1", "what day is it"));
        assertThat(system(seen.get(0))).contains("Today is 2026-12-19.");
        assertThat(ofType(events("contexter", "x1"), SessionEvent.HookApplied.class)).extracting(h -> h.decision())
                .containsExactly("ADD_CONTEXT");
    }

    @Test
    void aBeforeOutputHookRejectsAndTheModelTriesAgain() {
        AtomicInteger calls = new AtomicInteger();
        script("reviewer", r -> calls.incrementAndGet() == 1 ? reply(r, "I guarantee it.") : reply(r, "We will try."));
        TurnResult r = await(runtime.agents().ask("reviewer", "o1", "promise?"));
        assertThat(r.text()).isEqualTo("We will try.");
        assertThat(ofType(events("reviewer", "o1"), SessionEvent.OutputRejected.class)).hasSize(1);
    }

    @Test
    void aSlowBeforeHookFailsClosedAndASlowAfterHookFailsOpen() {
        script("slowclosed", r -> hasToolResult(r, "issue_refund") ? reply(r, toolResult(r, "issue_refund"))
                : callTool(r, "", "issue_refund", Map.of("amount", 1)));
        int before = refundsIssued.size();
        TurnResult closed = await(runtime.agents().ask("slowclosed", "sc1", "refund"));
        assertThat(closed.text()).contains("timed out");
        assertThat(refundsIssued).hasSize(before);
        assertThat(ofType(events("slowclosed", "sc1"), SessionEvent.HookApplied.class)).extracting(h -> h.decision())
                .containsExactly("FAILED_CLOSED");

        script("slowopen", r -> hasToolResult(r, "lookup_order") ? reply(r, toolResult(r, "lookup_order"))
                : callTool(r, "", "lookup_order", Map.of("id", "o-9")));
        TurnResult open = await(runtime.agents().ask("slowopen", "so1", "where is it"));
        assertThat(open.text()).contains("shipped");
        assertThat(ofType(events("slowopen", "so1"), SessionEvent.HookApplied.class)).extracting(h -> h.decision())
                .containsExactly("FAILED_OPEN");
    }

    @Test
    void replayUsesRecordedHookOutcomesOrRunsTheHooksAgain() {
        script("redactor", r -> hasToolResult(r, "customer_profile") ? reply(r, "ok") : callTool(r, "", "customer_profile", Map.of()));
        await(runtime.agents().ask("redactor", "rp1", "who"));
        ReplayReport same = await(runtime.replay().runReplay("redactor", "rp1", ReplayOptions.sameModel()));
        assertThat(same.notes()).noneMatch(n -> n.contains("hooks run again"));
        ReplayReport again = await(runtime.replay().runReplay("redactor", "rp1", ReplayOptions.sameModel().runningHooks()));
        // The raw result went through the same hook, so the model sees the same redacted result.
        assertThat(again.notes()).noneMatch(n -> n.contains("hooks run again"));
        assertThat(again.allMatch()).isTrue();
    }
}
