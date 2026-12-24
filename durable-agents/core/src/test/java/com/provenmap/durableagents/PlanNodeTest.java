package com.provenmap.durableagents;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.approval.Decision;
import com.provenmap.durableagents.inbox.PendingTask;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ModelRequest;
import com.provenmap.durableagents.model.ModelResponse;
import com.provenmap.durableagents.model.ScriptedModelGateway;
import com.provenmap.durableagents.replay.PlanDiff;
import com.provenmap.durableagents.replay.ReplayOptions;
import com.provenmap.durableagents.replay.ReplayReport;
import com.provenmap.durableagents.tool.Tool;
import com.provenmap.durableagents.tool.ToolDescriptor;
import com.provenmap.durableagents.tool.ToolException;
import com.provenmap.durableagents.tool.ToolInvocation;
import com.provenmap.durableagents.tool.ToolRegistry;
import com.provenmap.durableagents.workflow.PublishResult;
import com.provenmap.durableagents.workflow.StartOptions;
import com.provenmap.durableagents.workflow.WorkflowResult;
import com.provenmap.durableagents.workflow.WorkflowStatus;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static com.provenmap.durableagents.TestSupport.await;
import static com.provenmap.durableagents.TestSupport.waitUntil;
import static com.provenmap.durableagents.model.ScriptedModelGateway.lastUserText;
import static com.provenmap.durableagents.model.ScriptedModelGateway.reply;
import static org.assertj.core.api.Assertions.assertThat;

/** Plan nodes: an agent writes the steps, the library checks, guards, records and runs them. */
class PlanNodeTest {

    static ActorTestKit kit;
    static DurableAgents runtime;
    static JournalRecorder journal;
    static final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
    /** Planner scripts by goal. Each gets the parsed planner input and how many times it was asked for this goal. */
    static final Map<String, Function<JsonNode, String>> planners = new ConcurrentHashMap<>();
    static final Map<String, AtomicInteger> asked = new ConcurrentHashMap<>();

    static Tool tool(String name, boolean fails) {
        return new Tool() {
            @Override
            public ToolDescriptor descriptor() {
                return new ToolDescriptor(name, name, Json.parse("{\"type\":\"object\"}"), null, false, true, null);
            }

            @Override
            public CompletionStage<JsonNode> invoke(ToolInvocation inv) {
                calls.computeIfAbsent(name, k -> new AtomicInteger()).incrementAndGet();
                if (fails) return CompletableFuture.failedFuture(new ToolException(ToolException.Kind.FATAL, name + " failed"));
                return CompletableFuture.completedFuture(Json.object().put("tool", name).set("args", inv.arguments()));
            }
        };
    }

    static int calls(String tool) {
        AtomicInteger a = calls.get(tool);
        return a == null ? 0 : a.get();
    }

    static ModelResponse plan(ModelRequest r) {
        JsonNode in = Json.parseLenient(lastUserText(r));
        String goal = in == null ? "" : in.path("goal").asText();
        if (in != null && in.has("feedback")) goal = goal + "";
        asked.computeIfAbsent(goal, k -> new AtomicInteger()).incrementAndGet();
        Function<JsonNode, String> p = planners.get(goal);
        return reply(r, p == null ? "{}" : p.apply(in));
    }

    @BeforeAll
    static void start() {
        kit = TestSupport.testKit();
        journal = JournalRecorder.install(kit.system());
        ToolRegistry tools = new ToolRegistry();
        for (String n : List.of("pl-lookup", "pl-refund", "pl-reserve", "pl-release", "pl-notify")) tools.register(tool(n, false));
        tools.register(tool("pl-broken", true));
        runtime = DurableAgents.builder(kit.system())
                .modelGateway(new ScriptedModelGateway(PlanNodeTest::plan))
                .tools(tools)
                .agent(AgentDefinition.builder("pl-planner", "1").prompt("plan", "1", "Write a plan as JSON.")
                        .model("test").outputSchema(Json.parse("""
                                {"type":"object","required":["start","nodes"],"properties":{"start":{"type":"string"},"nodes":{"type":"array"}}}"""))
                        .build())
                .start();
    }

    @AfterAll
    static void stop() {
        kit.shutdownTestKit();
    }

    static void publish(String id, String planNodeExtra) {
        String json = """
                {"schemaVersion":"1","id":"%s","start":"resolve","nodes":[
                  {"id":"resolve","type":"plan","agent":"pl-planner","goal":"%s",
                   "allow":{"tools":[{"tool":"pl-lookup"},{"tool":"pl-notify"},{"tool":"pl-broken"},
                                     {"tool":"pl-refund","approval":{"when":"args.amount > 50","role":"pl-finance"}},
                                     {"tool":"pl-reserve","compensate":"pl-release"}],
                            "events":["pl-go"]}%s,
                   "next":"done"},
                  {"id":"done","type":"end","result":"state.resolve"}]}""".formatted(id, id, planNodeExtra);
        PublishResult r = await(runtime.workflows().publish(Json.parse(json), "test"));
        assertThat(r.published()).as(r.validation().toString()).isTrue();
    }

    static void start(String workflow, String instance, String input) {
        await(runtime.workflows().start(workflow, instance, Json.parse(input), StartOptions.defaults()));
    }

    static long events(String instance, String type) {
        return journal.forPrefix("durable-agents-workflow|" + instance).stream()
                .filter(w -> w.event().getClass().getSimpleName().equals(type)).count();
    }

    @Test
    void aPlanIsRecordedOnceAndACrashResumesItWithoutAskingThePlannerAgain() {
        planners.put("pl-once", in -> """
                {"start":"look","nodes":[
                  {"id":"look","type":"tool","tool":"pl-lookup","input":"{'orderId': input.orderId}","next":"wait"},
                  {"id":"wait","type":"event","event":"pl-go","correlation":"input.orderId","next":"end"},
                  {"id":"end","type":"end","result":"{'outcome': 'looked up', 'order': state.look.args.orderId}"}]}""");
        publish("pl-once", "");
        start("pl-once", "pl-once-1", "{\"orderId\":\"O-1\"}");
        waitUntil(Duration.ofSeconds(5), () -> events("pl-once-1", "PlanAccepted") == 1);
        waitUntil(Duration.ofSeconds(5), () -> calls("pl-lookup") >= 1);
        runtime.workflows().simulateCrash("pl-once-1");
        runtime.workflows().simulateCrash("pl-once-1~resolve#1");
        TaskNodeTest.sleep(800);
        waitUntil(Duration.ofSeconds(5), () -> {
            try {
                return await(runtime.workflows().publishEvent("pl-go", "O-1", Json.object())) == 1;
            } catch (AssertionError e) {
                return false;
            }
        });
        WorkflowResult r = await(runtime.workflows().awaitResult("pl-once-1", Duration.ofSeconds(10)));
        assertThat(r.status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
        assertThat(r.result().path("order").asText()).isEqualTo("O-1");
        assertThat(asked.get("pl-once").get()).isEqualTo(1);
        assertThat(events("pl-once-1", "PlanAccepted")).isEqualTo(1);
        assertThat(await(runtime.workflows().status("pl-once-1~resolve#1")).startedBy()).isEqualTo("plan:pl-once-1/resolve#1");
    }

    @Test
    void aPlanThatBreaksTheRulesIsSentBackThenFailsTheStepAfterTheTriesRunOut() {
        planners.put("pl-retry", in -> in.has("feedback")
                ? "{\"start\":\"n\",\"nodes\":[{\"id\":\"n\",\"type\":\"tool\",\"tool\":\"pl-notify\",\"next\":\"e\"},{\"id\":\"e\",\"type\":\"end\"}]}"
                : "{\"start\":\"x\",\"nodes\":[{\"id\":\"x\",\"type\":\"tool\",\"tool\":\"delete_everything\",\"next\":\"e\"},{\"id\":\"e\",\"type\":\"end\"}]}");
        publish("pl-retry", "");
        start("pl-retry", "pl-retry-1", "{}");
        assertThat(await(runtime.workflows().awaitResult("pl-retry-1", Duration.ofSeconds(10))).status())
                .isEqualTo(WorkflowStatus.Status.COMPLETED);
        assertThat(asked.get("pl-retry").get()).isEqualTo(2);
        assertThat(events("pl-retry-1", "PlanRejected")).isEqualTo(1);

        planners.put("pl-never", in -> {
            StringBuilder b = new StringBuilder("{\"start\":\"a0\",\"nodes\":[");
            for (int i = 0; i < 5; i++) b.append("{\"id\":\"a").append(i).append("\",\"type\":\"tool\",\"tool\":\"pl-notify\",\"next\":\"a").append(i + 1).append("\"},");
            return b.append("{\"id\":\"a5\",\"type\":\"end\"}]}").toString();
        });
        publish("pl-never", ",\"limits\":{\"maxSteps\":3,\"maxPlanAttempts\":2}");
        start("pl-never", "pl-never-1", "{}");
        WorkflowResult r = await(runtime.workflows().awaitResult("pl-never-1", Duration.ofSeconds(10)));
        assertThat(r.status()).isEqualTo(WorkflowStatus.Status.FAILED);
        assertThat(r.failure()).contains("No acceptable plan after 2 tries").contains("at most 3");
    }

    @Test
    void theEngineAddsTheApprovalBeforeARefundEvenWhenThePlanLeavesItOut() {
        planners.put("pl-guard", in -> """
                {"start":"refund","nodes":[
                  {"id":"refund","type":"tool","tool":"pl-refund","input":"{'amount': input.amount}","next":"end"},
                  {"id":"end","type":"end","result":"{'refunded': state.refund.args.amount}"}]}""");
        publish("pl-guard", "");
        int before = calls("pl-refund");
        start("pl-guard", "pl-guard-small", "{\"amount\":20}");
        assertThat(await(runtime.workflows().awaitResult("pl-guard-small", Duration.ofSeconds(10))).result().path("refunded").asInt())
                .isEqualTo(20);
        assertThat(calls("pl-refund")).isEqualTo(before + 1);

        start("pl-guard", "pl-guard-big", "{\"amount\":120}");
        waitUntil(Duration.ofSeconds(5), () -> !await(runtime.tasks().pending("pl-finance")).isEmpty());
        assertThat(calls("pl-refund")).isEqualTo(before + 1); // held until a person decides
        PendingTask t = await(runtime.tasks().pending("pl-finance")).get(0);
        assertThat(t.details().path("amount").asInt()).isEqualTo(120);
        await(runtime.tasks().decide(t.task().taskId(), Decision.approve("fin-1")));
        WorkflowResult r = await(runtime.workflows().awaitResult("pl-guard-big", Duration.ofSeconds(10)));
        assertThat(r.result().path("refunded").asInt()).isEqualTo(120);
        assertThat(calls("pl-refund")).isEqualTo(before + 2);
    }

    @Test
    void aLaterFailureRunsTheCompensationOfToolsThePlanAlreadyRan() {
        planners.put("pl-undo", in -> """
                {"start":"hold","nodes":[
                  {"id":"hold","type":"tool","tool":"pl-reserve","next":"boom"},
                  {"id":"boom","type":"tool","tool":"pl-broken","next":"end"},
                  {"id":"end","type":"end"}]}""");
        publish("pl-undo", "");
        int released = calls("pl-release");
        start("pl-undo", "pl-undo-1", "{}");
        WorkflowResult r = await(runtime.workflows().awaitResult("pl-undo-1", Duration.ofSeconds(10)));
        assertThat(r.status()).isEqualTo(WorkflowStatus.Status.FAILED);
        assertThat(calls("pl-release")).isEqualTo(released + 1);
    }

    @Test
    void replanningPlansOnlyTheRemainingWorkAndNeverRunsFinishedStepsAgain() {
        planners.put("pl-replan", in -> in.has("feedback") && in.get("feedback").has("previousPlanFailed")
                ? "{\"start\":\"tell\",\"nodes\":[{\"id\":\"tell\",\"type\":\"tool\",\"tool\":\"pl-notify\",\"next\":\"end\"},"
                  + "{\"id\":\"end\",\"type\":\"end\",\"result\":\"{'v': 2}\"}]}"
                : "{\"start\":\"look\",\"nodes\":[{\"id\":\"look\",\"type\":\"tool\",\"tool\":\"pl-lookup\",\"next\":\"boom\"},"
                  + "{\"id\":\"boom\",\"type\":\"tool\",\"tool\":\"pl-broken\",\"next\":\"end\"},{\"id\":\"end\",\"type\":\"end\"}]}");
        publish("pl-replan", ",\"replan\":{\"maxTimes\":1}");
        int looked = calls("pl-lookup");
        start("pl-replan", "pl-replan-1", "{}");
        WorkflowResult r = await(runtime.workflows().awaitResult("pl-replan-1", Duration.ofSeconds(10)));
        assertThat(r.status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
        assertThat(r.result().path("v").asInt()).isEqualTo(2);
        assertThat(calls("pl-lookup")).isEqualTo(looked + 1);
        assertThat(events("pl-replan-1", "PlanFailed")).isEqualTo(1);
        assertThat(events("pl-replan-1", "PlanAccepted")).isEqualTo(2);
        assertThat(await(runtime.workflows().status("pl-replan-1~resolve#1~v2")).status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
    }

    @Test
    void approvePlanHoldsThePlanAndAnEditedPlanIsCheckedAgain() {
        planners.put("pl-approve", in -> "{\"start\":\"look\",\"nodes\":[{\"id\":\"look\",\"type\":\"tool\",\"tool\":\"pl-lookup\",\"next\":\"end\"},"
                + "{\"id\":\"end\",\"type\":\"end\",\"result\":\"{'by': 'planner'}\"}]}");
        publish("pl-approve", ",\"approvePlan\":{\"role\":\"pl-lead\",\"when\":\"input.amount > 200\"}");
        start("pl-approve", "pl-approve-1", "{\"amount\":300}");
        waitUntil(Duration.ofSeconds(5), () -> !await(runtime.tasks().pending("pl-lead")).isEmpty());
        PendingTask t = await(runtime.tasks().pending("pl-lead")).get(0);
        assertThat(t.details().path("plan").path("nodes").size()).isEqualTo(2);
        assertThat(await(runtime.workflows().status("pl-approve-1")).status()).isEqualTo(WorkflowStatus.Status.RUNNING);

        JsonNode bad = Json.parse("{\"start\":\"x\",\"nodes\":[{\"id\":\"x\",\"type\":\"tool\",\"tool\":\"rm_rf\",\"next\":\"e\"},{\"id\":\"e\",\"type\":\"end\"}]}");
        Tasks.DecisionResult refused = await(runtime.tasks().decide(t.task().taskId(),
                Decision.complete(Json.object().set("plan", bad), "lead-1")));
        assertThat(refused.accepted()).isFalse();
        assertThat(refused.message()).contains("rm_rf");

        JsonNode edited = Json.parse("{\"start\":\"tell\",\"nodes\":[{\"id\":\"tell\",\"type\":\"tool\",\"tool\":\"pl-notify\",\"next\":\"end\"},"
                + "{\"id\":\"end\",\"type\":\"end\",\"result\":\"{'by': 'lead'}\"}]}");
        assertThat(await(runtime.tasks().decide(t.task().taskId(), Decision.complete(Json.object().set("plan", edited), "lead-1")))
                .accepted()).isTrue();
        WorkflowResult r = await(runtime.workflows().awaitResult("pl-approve-1", Duration.ofSeconds(10)));
        assertThat(r.result().path("by").asText()).isEqualTo("lead");

        start("pl-approve", "pl-approve-small", "{\"amount\":30}");
        assertThat(await(runtime.workflows().awaitResult("pl-approve-small", Duration.ofSeconds(10))).result().path("by").asText())
                .isEqualTo("planner");
    }

    @Test
    void replayWithAnotherModelReportsThePlanDifferenceAndCallsNoTool() {
        planners.put("pl-replay", in -> "{\"start\":\"look\",\"nodes\":[{\"id\":\"look\",\"type\":\"tool\",\"tool\":\"pl-lookup\",\"next\":\"end\"},"
                + "{\"id\":\"end\",\"type\":\"end\"}]}");
        publish("pl-replay", "");
        start("pl-replay", "pl-replay-1", "{}");
        await(runtime.workflows().awaitResult("pl-replay-1", Duration.ofSeconds(10)));
        int toolCalls = calls.values().stream().mapToInt(AtomicInteger::get).sum();
        ScriptedModelGateway other = new ScriptedModelGateway(r -> reply(r,
                "{\"start\":\"tell\",\"nodes\":[{\"id\":\"tell\",\"type\":\"tool\",\"tool\":\"pl-notify\",\"next\":\"end\"},{\"id\":\"end\",\"type\":\"end\"}]}"));
        ReplayReport rep = await(runtime.replay().stepReplay("pl-planner", "pl-replay-1/resolve#1/planner",
                ReplayOptions.model("m2").via(other)));
        ReplayReport.Step step = rep.steps().stream().filter(s -> s.kind().equals("model_call")).findFirst().orElseThrow();
        PlanDiff diff = PlanDiff.of(step.recorded(), step.replayed());
        assertThat(diff.same()).isFalse();
        assertThat(diff.removed()).anyMatch(s -> s.contains("pl-lookup"));
        assertThat(diff.added()).anyMatch(s -> s.contains("pl-notify"));
        assertThat(calls.values().stream().mapToInt(AtomicInteger::get).sum()).isEqualTo(toolCalls);
    }
}
