package io.durableagents;

import com.fasterxml.jackson.databind.JsonNode;
import io.durableagents.agent.AgentDefinition;
import io.durableagents.agent.Budget;
import io.durableagents.agent.TurnResult;
import io.durableagents.agent.internal.SessionEvent;
import io.durableagents.approval.ApprovalRule;
import io.durableagents.approval.Decision;
import io.durableagents.hook.AgentHook;
import io.durableagents.hook.DeclarativeHook;
import io.durableagents.hook.HookContext;
import io.durableagents.hook.HookDecision;
import io.durableagents.hook.HookPoint;
import io.durableagents.hook.Hooks;
import io.durableagents.inbox.PendingTask;
import io.durableagents.json.Json;
import io.durableagents.model.ModelException;
import io.durableagents.model.ModelGateway;
import io.durableagents.model.ModelRequest;
import io.durableagents.model.ModelResponse;
import io.durableagents.model.PriceTable;
import io.durableagents.model.ScriptedModelGateway;
import io.durableagents.model.ToolSpec;
import io.durableagents.payload.InMemoryPayloadStore;
import io.durableagents.replay.Replay;
import io.durableagents.replay.ReplayOptions;
import io.durableagents.replay.ReplayReport;
import io.durableagents.skill.AgentProfile;
import io.durableagents.skill.DefinitionResolver;
import io.durableagents.skill.ResolvedSkill;
import io.durableagents.skill.Skill;
import io.durableagents.skill.SkillRef;
import io.durableagents.skill.SkillRegistry;
import io.durableagents.tool.Tool;
import io.durableagents.tool.ToolDescriptor;
import io.durableagents.tool.ToolInvocation;
import io.durableagents.tool.ToolRegistry;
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

import static io.durableagents.TestSupport.await;
import static io.durableagents.TestSupport.waitUntil;
import static io.durableagents.model.ScriptedModelGateway.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SkillsTest {

    static ActorTestKit kit;
    static DurableAgents runtime;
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
        DurableAgents.Builder b = DurableAgents.builder(kit.system())
                .modelGateway(router)
                .payloadStore(new InMemoryPayloadStore())
                .tools(tools)
                .prices(PriceTable.free())
                .skill(ORDERS).skill(REFUNDS).skill(ESCALATION)
                .profile(AgentProfile.builder("base", "1")
                        .prompt("base-prompt", "1", "You are a support agent.")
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
        b.skill(io.durableagents.skill.SkillFolder.fromClasspath("skills/refund-desk"));
        b.agent(def("desk").skill("refund-desk").build());
        runtime = b.start();
    }

    static final io.durableagents.governance.Principal ADMIN = io.durableagents.governance.Principal.of("ada",
            io.durableagents.governance.RoleGrant.of(io.durableagents.governance.ConsoleRole.ADMIN));

    static io.durableagents.governance.Governance.Outcome policy(io.durableagents.governance.PolicyChange c) {
        return await(runtime.governance().changePolicy(ADMIN, List.of(c), -1, "test"));
    }

    static AgentDefinition.Builder def(String type) {
        return AgentDefinition.builder(type, "1").prompt(type + "-prompt", "1", "You are the " + type + " agent.").model(type);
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
                .register(AgentProfile.builder("root", "1").prompt("p", "1", "root").skill("orders").build())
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
                .register(AgentProfile.builder("strict", "1").prompt("p", "1", "x").skill(SkillRef.of("refunds").asRequired()).build());
        assertThatThrownBy(() -> DefinitionResolver.resolve(AgentDefinition.builder("d", "1").model("m")
                .extend("strict").skill(SkillRef.remove("refunds")).build(), reg))
                .isInstanceOf(DefinitionResolver.ResolutionException.class)
                .hasMessageContaining("refunds");
        // Without the required mark, removal works.
        reg.register(AgentProfile.builder("loose", "1").prompt("p", "1", "x").skill("refunds").build());
        AgentDefinition d = DefinitionResolver.resolve(AgentDefinition.builder("d", "1").model("m")
                .extend("loose").skill(SkillRef.remove("refunds")).build(), reg);
        assertThat(d.skillSet()).isEmpty();
    }

    @Test
    void aMoreSpecificLevelCanTightenARuleButNotLoosenIt() {
        SkillRegistry reg = registry()
                .register(AgentProfile.builder("ops", "1").prompt("p", "1", "x")
                        .tool("issue_refund", ApprovalRule.always("ops")).build())
                .register(AgentProfile.builder("flexible", "1").prompt("p", "1", "x")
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
                .register(AgentProfile.builder("capped", "1").prompt("p", "1", "x").model("big", null).pin("model")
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
            runtime.services().skillSettings = io.durableagents.skill.SkillSettingsSource.NONE;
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
    void changingASkillSettingInThePolicyChangesTheNextTurnsApprovals() {
        script("thresholds", r -> hasToolResult(r, "issue_refund") ? reply(r, "refunded")
                : callTool(r, "", "issue_refund", Map.of("amount", 300)));
        // 300 is above the default limit of 100: the turn waits for finance.
        CompletionStage<TurnResult> waiting = runtime.agents().ask("thresholds", "th-1", "refund 300");
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.tasks().pending("finance")).stream()
                .anyMatch(t -> t.task().source().contains("thresholds")));
        assertThat(policy(new io.durableagents.governance.PolicyChange.SetSkillSettings("thresholds", "refunds",
                Json.object().put("limit", 500))).done()).isTrue();
        assertThat(await(runtime.agents().ask("thresholds", "th-2", "refund 300")).text()).isEqualTo("refunded");
        // A value that does not match the skill's settings schema is refused.
        var bad = policy(new io.durableagents.governance.PolicyChange.SetSkillSettings("thresholds", "refunds",
                Json.object().put("limit", "lots")));
        assertThat(bad.done()).isFalse();
        assertThat(bad.message()).contains("refunds");
        PendingTask t = await(runtime.tasks().pending("finance")).stream()
                .filter(x -> x.task().source().contains("thresholds")).findFirst().orElseThrow();
        await(runtime.tasks().decide(t.task().taskId(), Decision.approve("fin-1")));
        assertThat(await(waiting).text()).isEqualTo("refunded");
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
        io.durableagents.skill.SkillTestKit kit = io.durableagents.skill.SkillTestKit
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
            assertThat(d.now().outcome()).isEqualTo(io.durableagents.skill.SkillTestKit.Outcome.ASKS);
        });
    }

    // ------------------------------------------------------------------------------------------------
    // Hooks
    // ------------------------------------------------------------------------------------------------

    @Test
    void aDeclarativeHookAddedInThePolicyAppliesWithoutARedeploy() {
        script("plain", r -> hasToolResult(r, "issue_refund") ? reply(r, toolResult(r, "issue_refund"))
                : callTool(r, "", "issue_refund", Map.of("amount", 20)));
        assertThat(await(runtime.agents().ask("plain", "ph-1", "refund")).text()).contains("refunded");
        DeclarativeHook cap = DeclarativeHook.parse(Json.parse("""
                {"id":"cap-10","point":"BEFORE_TOOL_CALL","tools":["issue_refund"],"when":"args.amount > 10",
                 "action":"DENY","message":"Refunds above 10 are paused today"}"""));
        assertThat(policy(new io.durableagents.governance.PolicyChange.SetHook("plain", cap)).done()).isTrue();
        assertThat(await(runtime.agents().ask("plain", "ph-2", "refund")).text()).contains("paused today");
        assertThat(ofType(events("plain", "ph-2"), SessionEvent.HookApplied.class)).extracting(h -> h.hookId())
                .containsExactly("cap-10");
        assertThat(policy(new io.durableagents.governance.PolicyChange.RemoveHook("plain", "cap-10")).done()).isTrue();
        assertThat(await(runtime.agents().ask("plain", "ph-3", "refund")).text()).contains("refunded");
        // A condition that does not parse is refused.
        DeclarativeHook broken = DeclarativeHook.parse(Json.parse("""
                {"id":"broken","point":"BEFORE_TOOL_CALL","when":"args.amount >","action":"DENY"}"""));
        assertThat(policy(new io.durableagents.governance.PolicyChange.SetHook("plain", broken)).done()).isFalse();
    }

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
