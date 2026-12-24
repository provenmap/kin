package com.provenmap.durableagents;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.agent.TurnResult;
import com.provenmap.durableagents.agent.internal.SessionEvent;
import com.provenmap.durableagents.approval.ApprovalRule;
import com.provenmap.durableagents.approval.Decision;
import com.provenmap.durableagents.governance.ConsoleRole;
import com.provenmap.durableagents.governance.Governance;
import com.provenmap.durableagents.governance.PolicyChange;
import com.provenmap.durableagents.governance.Principal;
import com.provenmap.durableagents.governance.RoleGrant;
import com.provenmap.durableagents.hook.DeclarativeHook;
import com.provenmap.durableagents.inbox.PendingTask;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ModelException;
import com.provenmap.durableagents.model.ModelGateway;
import com.provenmap.durableagents.model.ModelRequest;
import com.provenmap.durableagents.model.ModelResponse;
import com.provenmap.durableagents.model.PriceTable;
import com.provenmap.durableagents.model.ScriptedModelGateway;
import com.provenmap.durableagents.payload.InMemoryPayloadStore;
import com.provenmap.durableagents.replay.Replay;
import com.provenmap.durableagents.skill.Skill;
import com.provenmap.durableagents.tool.Tool;
import com.provenmap.durableagents.tool.ToolDescriptor;
import com.provenmap.durableagents.tool.ToolInvocation;
import com.provenmap.durableagents.tool.ToolRegistry;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.persistence.testkit.javadsl.PersistenceTestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import static com.provenmap.durableagents.TestSupport.await;
import static com.provenmap.durableagents.TestSupport.waitUntil;
import static com.provenmap.durableagents.model.ScriptedModelGateway.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Skill settings and hooks set in the live policy reach the next turn, with no redeploy. */
class PolicySkillsTest {

    static ActorTestKit kit;
    static DurableAgents runtime;
    static PersistenceTestKit journal;
    static final Map<String, ModelGateway> models = new ConcurrentHashMap<>();
    static final Principal ADMIN = Principal.of("ada", RoleGrant.of(ConsoleRole.ADMIN));

    record EchoTool(String name, Function<JsonNode, JsonNode> answer) implements Tool {
        @Override
        public ToolDescriptor descriptor() {
            return new ToolDescriptor(name, "Test tool " + name, Json.parse("{\"type\":\"object\"}"), null, false, true, null);
        }

        @Override
        public CompletionStage<JsonNode> invoke(ToolInvocation invocation) {
            return CompletableFuture.completedFuture(answer.apply(invocation.arguments()));
        }
    }

    static final Skill REFUNDS = Skill.builder("refunds", "1")
            .description("Issues refunds")
            .section("refunds", "Refunds", "Refund up to {{settings.limit}} without asking.")
            .setting("limit", "number", 100)
            .tool("issue_refund", ApprovalRule.above("args.amount > settings.limit", "finance"))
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
        runtime = DurableAgents.builder(kit.system())
                .extension(Governance.extension())
                .modelGateway(router)
                .payloadStore(new InMemoryPayloadStore())
                .tools(new ToolRegistry().register(new EchoTool("issue_refund",
                        a -> Json.object().put("refunded", a.path("amount").asInt()))))
                .prices(PriceTable.free())
                .skill(REFUNDS)
                .agent(def("thresholds").skill("refunds").build())
                .agent(def("plain").tool("issue_refund").build())
                .start();
    }

    @AfterAll
    static void stop() {
        kit.shutdownTestKit();
    }

    static AgentDefinition.Builder def(String type) {
        return AgentDefinition.builder(type, "1").prompt(type + "-prompt", "1", "You are the " + type + " agent.").model(type);
    }

    static void script(String model, Function<ModelRequest, ModelResponse> script) {
        models.put(model, new ScriptedModelGateway(script));
    }

    static Governance.Outcome policy(PolicyChange c) {
        return await(Governance.of(runtime).changePolicy(ADMIN, List.of(c), -1, "test"));
    }

    static List<Object> events(String type, String sessionId) {
        return journal.persistedInStorage(Replay.PersistenceIds.session(type, sessionId));
    }

    static <T> List<T> ofType(List<Object> events, Class<T> type) {
        return events.stream().filter(type::isInstance).map(type::cast).toList();
    }

    @Test
    void changingASkillSettingInThePolicyChangesTheNextTurnsApprovals() {
        script("thresholds", r -> hasToolResult(r, "issue_refund") ? reply(r, "refunded")
                : callTool(r, "", "issue_refund", Map.of("amount", 300)));
        // 300 is above the default limit of 100: the turn waits for finance.
        CompletionStage<TurnResult> waiting = runtime.agents().ask("thresholds", "th-1", "refund 300");
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.tasks().pending("finance")).stream()
                .anyMatch(t -> t.task().source().contains("thresholds")));
        assertThat(policy(new PolicyChange.SetSkillSettings("thresholds", "refunds",
                Json.object().put("limit", 500))).done()).isTrue();
        assertThat(await(runtime.agents().ask("thresholds", "th-2", "refund 300")).text()).isEqualTo("refunded");
        // A value that does not match the skill's settings schema is refused.
        var bad = policy(new PolicyChange.SetSkillSettings("thresholds", "refunds",
                Json.object().put("limit", "lots")));
        assertThat(bad.done()).isFalse();
        assertThat(bad.message()).contains("refunds");
        PendingTask t = await(runtime.tasks().pending("finance")).stream()
                .filter(x -> x.task().source().contains("thresholds")).findFirst().orElseThrow();
        await(runtime.tasks().decide(t.task().taskId(), Decision.approve("fin-1")));
        assertThat(await(waiting).text()).isEqualTo("refunded");
    }


    @Test
    void aDeclarativeHookAddedInThePolicyAppliesWithoutARedeploy() {
        script("plain", r -> hasToolResult(r, "issue_refund") ? reply(r, toolResult(r, "issue_refund"))
                : callTool(r, "", "issue_refund", Map.of("amount", 20)));
        assertThat(await(runtime.agents().ask("plain", "ph-1", "refund")).text()).contains("refunded");
        DeclarativeHook cap = DeclarativeHook.parse(Json.parse("""
                {"id":"cap-10","point":"BEFORE_TOOL_CALL","tools":["issue_refund"],"when":"args.amount > 10",
                 "action":"DENY","message":"Refunds above 10 are paused today"}"""));
        assertThat(policy(new PolicyChange.SetHook("plain", cap)).done()).isTrue();
        assertThat(await(runtime.agents().ask("plain", "ph-2", "refund")).text()).contains("paused today");
        assertThat(ofType(events("plain", "ph-2"), SessionEvent.HookApplied.class)).extracting(h -> h.hookId())
                .containsExactly("cap-10");
        assertThat(policy(new PolicyChange.RemoveHook("plain", "cap-10")).done()).isTrue();
        assertThat(await(runtime.agents().ask("plain", "ph-3", "refund")).text()).contains("refunded");
        // A condition that does not parse is refused.
        DeclarativeHook broken = DeclarativeHook.parse(Json.parse("""
                {"id":"broken","point":"BEFORE_TOOL_CALL","when":"args.amount >","action":"DENY"}"""));
        assertThat(policy(new PolicyChange.SetHook("plain", broken)).done()).isFalse();
    }
}
