package com.provenmap.durableagents;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.agent.AgentCall;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.agent.TurnResult;
import com.provenmap.durableagents.agent.internal.SessionEvent;
import com.provenmap.durableagents.approval.ApprovalRule;
import com.provenmap.durableagents.approval.Decision;
import com.provenmap.durableagents.inbox.PendingTask;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ChatMessage;
import com.provenmap.durableagents.model.ModelException;
import com.provenmap.durableagents.model.ModelGateway;
import com.provenmap.durableagents.model.ModelRequest;
import com.provenmap.durableagents.model.ModelResponse;
import com.provenmap.durableagents.model.PriceTable;
import com.provenmap.durableagents.model.Role;
import com.provenmap.durableagents.model.ScriptedModelGateway;
import com.provenmap.durableagents.model.ToolCallRequest;
import com.provenmap.durableagents.model.ToolSpec;
import com.provenmap.durableagents.payload.InMemoryPayloadStore;
import com.provenmap.durableagents.replay.Replay;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static com.provenmap.durableagents.TestSupport.await;
import static com.provenmap.durableagents.TestSupport.waitUntil;
import static com.provenmap.durableagents.model.ScriptedModelGateway.*;
import static org.assertj.core.api.Assertions.assertThat;

class AgentCallTest {

    static ActorTestKit kit;
    static DurableAgents runtime;
    static PersistenceTestKit journal;
    static final Map<String, ModelGateway> models = new ConcurrentHashMap<>();

    /** Model calls that wait until the test answers them. */
    static final class Held {
        final List<ModelRequest> requests = new CopyOnWriteArrayList<>();
        final List<CompletableFuture<ModelResponse>> calls = new CopyOnWriteArrayList<>();

        ModelGateway gateway() {
            return (req, l) -> {
                requests.add(req);
                CompletableFuture<ModelResponse> f = new CompletableFuture<>();
                calls.add(f);
                return f;
            };
        }

        void answer(int i, String text) {
            calls.get(i).complete(reply(requests.get(i), text));
        }
    }

    /** A tool whose calls wait until the test releases them. */
    static final class GateTool implements Tool {
        final String name;
        final List<CompletableFuture<JsonNode>> calls = new CopyOnWriteArrayList<>();

        GateTool(String name) {
            this.name = name;
        }

        @Override
        public ToolDescriptor descriptor() {
            return new ToolDescriptor(name, "Waits for the test", Json.parse("{\"type\":\"object\"}"), null, false, true, null);
        }

        @Override
        public CompletionStage<JsonNode> invoke(ToolInvocation invocation) {
            CompletableFuture<JsonNode> f = new CompletableFuture<>();
            calls.add(f);
            return f;
        }
    }

    static final GateTool gateA = new GateTool("gate_a");
    static final GateTool gateB = new GateTool("gate_b");

    @BeforeAll
    static void start() {
        kit = TestSupport.testKit();
        journal = PersistenceTestKit.create(kit.system());
        ModelGateway router = (req, listener) -> {
            ModelGateway g = models.get(req.model());
            if (g == null) return CompletableFuture.failedFuture(new ModelException(ModelException.Kind.UNKNOWN_MODEL, req.model()));
            return g.call(req, listener);
        };
        DurableAgents.Builder b = DurableAgents.builder(kit.system())
                .modelGateway(router)
                .payloadStore(new InMemoryPayloadStore())
                .tools(new ToolRegistry().register(gateA).register(gateB))
                .prices(PriceTable.free().price("pricing", "1000", "1000").price("spender", "1000", "1000"));
        b.agent(def("support").agent("pricing").build());
        b.agent(def("pricing").purpose("Knows the price of every product").build());
        b.agent(def("fanout").agent("slowa").agent("slowb").build());
        b.agent(def("slowa").build());
        b.agent(def("slowb").build());
        b.agent(def("impatient").agent(AgentCall.to("sleeper").timeout(Duration.ofMillis(400))).build());
        b.agent(def("sleeper").build());
        b.agent(def("loopa").agent("loopb").build());
        b.agent(def("loopb").agent(AgentCall.to("loopa").namedSession("'cycle-1'")).build());
        b.agent(def("deep").agent(AgentCall.to("deep").maxDepth(2)).build());
        b.agent(def("triage").agent(AgentCall.to("returns").mode(AgentCall.Mode.HANDOFF)).build());
        b.agent(def("returns").build());
        b.agent(def("starter").agent(AgentCall.to("researcher").mode(AgentCall.Mode.START).wake(true)).build());
        b.agent(def("researcher").build());
        b.agent(def("chooser").agent(AgentCall.withCapability("approve")).build());
        b.agent(def("approver-a").capability("approve").build());
        b.agent(def("approver-b").capability("approve").build());
        b.agent(def("thrifty").agent(AgentCall.to("spender").maxSpend("0.000001")).build());
        b.agent(def("spender").build());
        b.agent(def("careful").agent(AgentCall.to("pricing").as("ask_prices").approval(ApprovalRule.always("ops"))).build());
        b.agent(def("crashcaller").agent("crashchild").build());
        b.agent(def("crashchild").build());
        b.agent(def("parallel").tool("gate_a").tool("gate_b").build());
        b.agent(def("oneatatime").tool("gate_a").tool("gate_b").sequentialTools().build());
        runtime = b.start();
    }

    static AgentDefinition.Builder def(String type) {
        return AgentDefinition.builder(type, "1").prompt(type + "-prompt", "1", "You are the " + type + " agent.").model(type);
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

    static ModelResponse callTools(ModelRequest r, List<ToolCallRequest> calls) {
        return new ModelResponse("", calls, estimateUsage(r, ""), r.model());
    }

    static ToolCallRequest call(String id, String tool, Object args) {
        return new ToolCallRequest(id, tool, Json.toJson(args));
    }

    // ------------------------------------------------------------------------------------------------

    @Test
    void callsAnotherAgentAndUsesItsAnswer() {
        script("pricing", r -> reply(r, "The kettle costs 42."));
        script("support", r -> hasToolResult(r, "ask_pricing")
                ? reply(r, "Pricing says: " + Json.parse(toolResult(r, "ask_pricing")).path("text").asText())
                : callTool(r, "I will ask pricing.", "ask_pricing", Map.of("request", "Price of the kettle?")));
        TurnResult r = await(runtime.agents().ask("support", "s1", "How much is the kettle?"));
        assertThat(r.completed()).isTrue();
        assertThat(r.text()).isEqualTo("Pricing says: The kettle costs 42.");
        assertThat(r.delegatedCost().signum()).isPositive();
        assertThat(r.totalCost()).isEqualByComparingTo(r.cost().add(r.delegatedCost()));

        List<Object> ev = events("support", "s1");
        SessionEvent.AgentCallStarted started = ofType(ev, SessionEvent.AgentCallStarted.class).get(0);
        assertThat(started.agentType()).isEqualTo("pricing");
        assertThat(started.mode()).isEqualTo("CALL");
        assertThat(ofType(ev, SessionEvent.DelegatedCostAdded.class)).hasSize(1);
        assertThat(ofType(ev, SessionEvent.ToolCallFinished.class)).hasSize(1);
        // The called agent ran one turn in its own session, which records who called it.
        List<Object> child = events("pricing", started.sessionId());
        SessionEvent.TurnStarted ts = ofType(child, SessionEvent.TurnStarted.class).get(0);
        assertThat(ts.callContext().chain()).containsExactly("support|s1");
        assertThat(ts.turnId()).isEqualTo(started.childTurnId());
    }

    @Test
    void theToolSpecDescribesTheCalledAgent() {
        java.util.concurrent.atomic.AtomicReference<List<ToolSpec>> seen = new java.util.concurrent.atomic.AtomicReference<>();
        script("support", r -> {
            seen.set(r.tools());
            return reply(r, "ok");
        });
        await(runtime.agents().ask("support", "spec-1", "hi"));
        ToolSpec spec = seen.get().stream().filter(t -> t.name().equals("ask_pricing")).findFirst().orElseThrow();
        assertThat(spec.description()).contains("Knows the price of every product").contains("Returns the agent's answer");
        assertThat(spec.inputSchema().path("required").toString()).contains("request");
    }

    @Test
    void runsSeveralCallsAtOnceAndKeepsResultsInCallOrder() {
        Held a = new Held();
        Held b = new Held();
        models.put("slowa", a.gateway());
        models.put("slowb", b.gateway());
        List<ModelRequest> seen = new CopyOnWriteArrayList<>();
        script("fanout", r -> {
            seen.add(r);
            if (hasToolResult(r, "ask_slowa")) return reply(r, "done");
            return callTools(r, List.of(call("c1", "ask_slowa", Map.of("request", "a?")),
                    call("c2", "ask_slowb", Map.of("request", "b?"))));
        });
        CompletionStage<TurnResult> f = runtime.agents().ask("fanout", "p1", "go");
        // Both called agents are working before either answers.
        waitUntil(Duration.ofSeconds(5), () -> a.calls.size() == 1 && b.calls.size() == 1);
        b.answer(0, "B first");
        a.answer(0, "A second");
        TurnResult r = await(f);
        assertThat(r.text()).isEqualTo("done");
        List<ChatMessage> msgs = seen.get(seen.size() - 1).messages();
        List<String> order = msgs.stream().filter(m -> m.role() == Role.TOOL).map(ChatMessage::toolCallId).toList();
        assertThat(order).containsExactly("c1", "c2");
    }

    @Test
    void stopsWaitingAfterTheTimeoutAndCancelsTheCalledTurn() {
        Held sleeper = new Held();
        models.put("sleeper", sleeper.gateway());
        script("impatient", r -> hasToolResult(r, "ask_sleeper")
                ? reply(r, "Gave up: " + Json.parse(toolResult(r, "ask_sleeper")).path("failureKind").asText())
                : callTool(r, "", "ask_sleeper", Map.of("request", "think")));
        TurnResult r = await(runtime.agents().ask("impatient", "t1", "go"));
        assertThat(r.text()).isEqualTo("Gave up: TIMEOUT");
        String childSession = ofType(events("impatient", "t1"), SessionEvent.AgentCallStarted.class).get(0).sessionId();
        waitUntil(Duration.ofSeconds(5), () -> !ofType(events("sleeper", childSession), SessionEvent.TurnCancelled.class).isEmpty());
    }

    @Test
    void refusesACallBackIntoASessionAlreadyInTheChain() {
        script("loopb", r -> hasToolResult(r, "ask_loopa")
                ? reply(r, "B got: " + toolResult(r, "ask_loopa"))
                : callTool(r, "", "ask_loopa", Map.of("request", "back to you")));
        script("loopa", r -> hasToolResult(r, "ask_loopb")
                ? reply(r, "A got: " + toolResult(r, "ask_loopb"))
                : callTool(r, "", "ask_loopb", Map.of("request", "over to you")));
        TurnResult r = await(runtime.agents().ask("loopa", "cycle-1", "start"));
        assertThat(r.completed()).isTrue();
        assertThat(r.text()).contains("already in this chain").contains("CALL_REFUSED");
    }

    @Test
    void refusesAChainLongerThanItsDepth() {
        script("deep", r -> hasToolResult(r, "ask_deep")
                ? reply(r, "below: " + toolResult(r, "ask_deep"))
                : callTool(r, "", "ask_deep", Map.of("request", "go deeper")));
        TurnResult r = await(runtime.agents().ask("deep", "d1", "start"));
        assertThat(r.completed()).isTrue();
        assertThat(r.text()).contains("longer than 2");
    }

    @Test
    void handsTheConversationOverAndTheOtherAgentAnswers() {
        script("returns", r -> reply(r, "Returns team here: " + lastUserText(r)));
        script("triage", r -> callTool(r, "This is for returns.", "hand_off_to_returns", Map.of("request", "Refund order 7")));
        TurnResult r = await(runtime.agents().ask("triage", "h1", "I want my money back"));
        assertThat(r.completed()).isTrue();
        assertThat(r.agentType()).isEqualTo("returns");
        assertThat(r.text()).startsWith("Returns team here:").contains("Refund order 7");
        List<Object> ev = events("triage", "h1");
        assertThat(ofType(ev, SessionEvent.TurnHandedOff.class)).hasSize(1);
        assertThat(ofType(ev, SessionEvent.TurnCompleted.class)).isEmpty();
    }

    @Test
    void startsAnAgentWithoutWaitingAndWakesWhenItAnswers() {
        Held researcher = new Held();
        models.put("researcher", researcher.gateway());
        List<ModelRequest> seen = new CopyOnWriteArrayList<>();
        script("starter", r -> {
            seen.add(r);
            String last = lastUserText(r);
            if (last != null && last.contains("have arrived")) return reply(r, "Read the findings");
            if (hasToolResult(r, "start_researcher")) return reply(r, "Started the research");
            return callTool(r, "", "start_researcher", Map.of("request", "Find suppliers"));
        });
        TurnResult first = await(runtime.agents().ask("starter", "w1", "research suppliers"));
        assertThat(first.text()).isEqualTo("Started the research");
        assertThat(Json.parse(toolResult(seen.get(seen.size() - 1), "start_researcher")).path("status").asText())
                .isEqualTo("started");
        waitUntil(Duration.ofSeconds(5), () -> researcher.calls.size() == 1);
        researcher.answer(0, "Three suppliers found");
        waitUntil(Duration.ofSeconds(5), () -> ofType(events("starter", "w1"), SessionEvent.TurnCompleted.class).size() == 2);
        ModelRequest wake = seen.get(seen.size() - 1);
        assertThat(wake.messages().stream().map(ChatMessage::content).filter(java.util.Objects::nonNull)
                .anyMatch(c -> c.contains("Three suppliers found"))).isTrue();
        assertThat(ofType(events("starter", "w1"), SessionEvent.AgentResultArrived.class)).hasSize(1);
    }

    @Test
    void picksAnAgentByCapability() {
        java.util.concurrent.atomic.AtomicReference<ToolSpec> spec = new java.util.concurrent.atomic.AtomicReference<>();
        script("approver-a", r -> reply(r, "A says no"));
        script("approver-b", r -> reply(r, "B says yes"));
        script("chooser", r -> {
            r.tools().stream().filter(t -> t.name().equals("ask_approve")).findFirst().ifPresent(spec::set);
            return hasToolResult(r, "ask_approve")
                    ? reply(r, Json.parse(toolResult(r, "ask_approve")).path("text").asText())
                    : callTool(r, "", "ask_approve", Map.of("agent", "approver-b", "request", "ok?"));
        });
        TurnResult r = await(runtime.agents().ask("chooser", "k1", "decide"));
        assertThat(r.text()).isEqualTo("B says yes");
        assertThat(spec.get().inputSchema().path("properties").path("agent").path("enum").toString())
                .contains("approver-a").contains("approver-b");
    }

    @Test
    void aSpendCapStopsTheCalledAgent() {
        script("spender", r -> reply(r, "Expensive answer"));
        script("thrifty", r -> hasToolResult(r, "ask_spender")
                ? reply(r, "Result: " + Json.parse(toolResult(r, "ask_spender")).path("failureKind").asText())
                : callTool(r, "", "ask_spender", Map.of("request", "think hard")));
        TurnResult r = await(runtime.agents().ask("thrifty", "b1", "go"));
        assertThat(r.text()).isEqualTo("Result: BUDGET");
    }

    @Test
    void aCallCanNeedApprovalFirst() {
        script("pricing", r -> reply(r, "12 euros"));
        script("careful", r -> hasToolResult(r, "ask_prices")
                ? reply(r, "Approved answer: " + Json.parse(toolResult(r, "ask_prices")).path("text").asText())
                : callTool(r, "", "ask_prices", Map.of("request", "price?")));
        CompletionStage<TurnResult> f = runtime.agents().ask("careful", "a1", "go");
        waitUntil(Duration.ofSeconds(5), () -> !await(runtime.tasks().pending("ops")).isEmpty());
        PendingTask task = await(runtime.tasks().pending("ops")).get(0);
        assertThat(await(runtime.tasks().decide(task.task().taskId(), Decision.approve("ops-1"))).accepted()).isTrue();
        assertThat(await(f).text()).isEqualTo("Approved answer: 12 euros");
    }

    @Test
    void theCallerCrashingDuringACallNeitherLosesNorRepeatsIt() {
        Held child = new Held();
        models.put("crashchild", child.gateway());
        script("crashcaller", r -> hasToolResult(r, "ask_crashchild")
                ? reply(r, "Child said: " + Json.parse(toolResult(r, "ask_crashchild")).path("text").asText())
                : callTool(r, "", "ask_crashchild", Map.of("request", "work")));
        CompletionStage<TurnResult> f = runtime.agents().ask("crashcaller", "x1", "go");
        waitUntil(Duration.ofSeconds(5), () -> child.calls.size() == 1);
        runtime.agents().simulateCrash("crashcaller", "x1");
        waitUntil(Duration.ofSeconds(5), () -> true);
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        child.answer(0, "finished once");
        waitUntil(Duration.ofSeconds(10), () -> ofType(events("crashcaller", "x1"), SessionEvent.TurnCompleted.class).size() == 1);
        assertThat(child.calls).hasSize(1);
        String childSession = ofType(events("crashcaller", "x1"), SessionEvent.AgentCallStarted.class).get(0).sessionId();
        assertThat(ofType(events("crashchild", childSession), SessionEvent.TurnStarted.class)).hasSize(1);
        assertThat(await(f).text()).isEqualTo("Child said: finished once");
    }

    @Test
    void toolsRunAtTheSameTimeUnlessTheAgentAsksForOneAtATime() {
        script("parallel", r -> hasToolResult(r, "gate_b") || hasToolResult(r, "gate_a") ? reply(r, "both done")
                : callTools(r, List.of(call("g1", "gate_a", Map.of()), call("g2", "gate_b", Map.of()))));
        int a0 = gateA.calls.size();
        int b0 = gateB.calls.size();
        CompletionStage<TurnResult> f = runtime.agents().ask("parallel", "g1", "go");
        waitUntil(Duration.ofSeconds(5), () -> gateA.calls.size() == a0 + 1 && gateB.calls.size() == b0 + 1);
        gateB.calls.get(b0).complete(Json.object().put("b", 1));
        gateA.calls.get(a0).complete(Json.object().put("a", 1));
        assertThat(await(f).text()).isEqualTo("both done");

        script("oneatatime", r -> hasToolResult(r, "gate_b") || hasToolResult(r, "gate_a") ? reply(r, "in order")
                : callTools(r, List.of(call("s1", "gate_a", Map.of()), call("s2", "gate_b", Map.of()))));
        int a1 = gateA.calls.size();
        int b1 = gateB.calls.size();
        CompletionStage<TurnResult> g = runtime.agents().ask("oneatatime", "g2", "go");
        waitUntil(Duration.ofSeconds(5), () -> gateA.calls.size() == a1 + 1);
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertThat(gateB.calls.size()).isEqualTo(b1);
        gateA.calls.get(a1).complete(Json.object());
        waitUntil(Duration.ofSeconds(5), () -> gateB.calls.size() == b1 + 1);
        gateB.calls.get(b1).complete(Json.object());
        assertThat(await(g).text()).isEqualTo("in order");
    }
}
