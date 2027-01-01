package com.provenmap.kin;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.approval.Decision;
import com.provenmap.kin.inbox.PendingTask;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ModelGateway;
import com.provenmap.kin.model.ModelRequest;
import com.provenmap.kin.model.ModelResponse;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.replay.Replay;
import com.provenmap.kin.replay.ReplayReport;
import com.provenmap.kin.tool.Tool;
import com.provenmap.kin.tool.ToolDescriptor;
import com.provenmap.kin.tool.ToolException;
import com.provenmap.kin.tool.ToolInvocation;
import com.provenmap.kin.tool.ToolRegistry;
import com.provenmap.kin.workflow.ExternalTask;
import com.provenmap.kin.workflow.PublishResult;
import com.provenmap.kin.workflow.StartOptions;
import com.provenmap.kin.workflow.ValidationResult;
import com.provenmap.kin.workflow.WorkflowResult;
import com.provenmap.kin.workflow.WorkflowStatus;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static com.provenmap.kin.TestSupport.await;
import static com.provenmap.kin.TestSupport.waitUntil;
import static com.provenmap.kin.model.ScriptedModelGateway.lastUserText;
import static com.provenmap.kin.model.ScriptedModelGateway.reply;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowTest {

    static ActorTestKit kit;
    static Kin runtime;
    static final List<ExternalTask> robotTasks = new CopyOnWriteArrayList<>();
    static final Map<String, AtomicInteger> toolCalls = new ConcurrentHashMap<>();
    static final Map<String, Integer> failuresLeft = new ConcurrentHashMap<>();

    /** A tool that counts its calls, fails while {@link #failuresLeft} says so, and echoes its input. */
    static Tool tool(String name, boolean idempotent) {
        return new Tool() {
            @Override
            public ToolDescriptor descriptor() {
                return new ToolDescriptor(name, name, Json.parse("{\"type\":\"object\"}"), null, false, idempotent, null);
            }

            @Override
            public CompletionStage<JsonNode> invoke(ToolInvocation inv) {
                toolCalls.computeIfAbsent(name, k -> new AtomicInteger()).incrementAndGet();
                int left = failuresLeft.getOrDefault(name, 0);
                if (left != 0) {
                    if (left > 0) failuresLeft.put(name, left - 1);
                    return CompletableFuture.failedFuture(new ToolException(
                            left < 0 ? ToolException.Kind.FATAL : ToolException.Kind.TRANSIENT, name + " failed"));
                }
                return CompletableFuture.completedFuture(Json.object().put("tool", name)
                        .put("key", inv.idempotencyKey()).set("input", inv.arguments()));
            }
        };
    }

    static final Function<ModelRequest, ModelResponse> classifier = r -> {
        String text = lastUserText(r);
        return reply(r, "{\"category\":\"" + (text.contains("broken") ? "damage" : "question") + "\"}");
    };

    @BeforeAll
    static void start() {
        kit = TestSupport.testKit();
        ToolRegistry tools = new ToolRegistry();
        for (String n : List.of("lookup", "reserve", "release", "charge", "flaky", "broken", "notify")) {
            tools.register(tool(n, !n.equals("charge")));
        }
        ModelGateway models = new ScriptedModelGateway(classifier);
        runtime = Kin.builder(kit.system())
                .modelGateway(models)
                .tools(tools)
                .agent(AgentDefinition.builder("classifier", "1").systemPrompt("classify", "1", "Classify the message.")
                        .model("test").outputSchema(Json.parse("""
                                {"type":"object","required":["category"],"properties":{"category":{"type":"string"}}}"""))
                        .build())
                .externalTasks("robots", task -> {
                    robotTasks.add(task);
                    return CompletableFuture.completedFuture(null);
                })
                .start();
    }

    @AfterAll
    static void stop() {
        kit.shutdownTestKit();
    }

    static String spec(String id, String start, String nodes) {
        return spec(id, start, nodes, null);
    }

    static String spec(String id, String start, String nodes, String inputSchema) {
        return "{\"schemaVersion\":\"1\",\"id\":\"" + id + "\",\"start\":\"" + start + "\","
                + (inputSchema == null ? "" : "\"inputSchema\":" + inputSchema + ",")
                + "\"nodes\":[" + nodes + "]}";
    }

    static int publish(String json) {
        PublishResult r = await(runtime.workflows().publish(Json.parse(json), "test"));
        assertThat(r.published()).as(r.validation().toString()).isTrue();
        return r.version();
    }

    static WorkflowResult run(String workflowId, String instanceId, String inputJson) {
        await(runtime.workflows().start(workflowId, instanceId, Json.parse(inputJson), StartOptions.defaults()));
        return await(runtime.workflows().awaitResult(instanceId, Duration.ofSeconds(10)));
    }

    static PendingTask taskFor(String role, String instanceId) {
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.tasks().pending(role)).stream()
                .anyMatch(t -> t.task().taskId().contains(instanceId)));
        return await(runtime.tasks().pending(role)).stream()
                .filter(t -> t.task().taskId().contains(instanceId)).findFirst().orElseThrow();
    }

    // ------------------------------------------------------------------------------------------------

    @Test
    void runsToolAgentAndDecisionStepsInOrder() {
        publish(spec("triage", "lookup", """
                {"id":"lookup","type":"tool","tool":"lookup","input":"{'orderId': input.orderId}","next":"classify"},
                {"id":"classify","type":"agent","agent":"classifier","input":"input.message","next":"route"},
                {"id":"route","type":"decision","branches":[{"when":"state.classify.category = 'damage'","next":"refund"}],
                 "otherwise":"done"},
                {"id":"refund","type":"tool","tool":"notify","input":"{'what':'refund'}","output":"actions.refund","next":"done"},
                {"id":"done","type":"end","result":"{'category': state.classify.category, 'order': state.lookup.input.orderId, 'refunded': $exists(state.actions.refund)}"}
                """));
        WorkflowResult r = run("triage", "tri-1", "{\"orderId\":\"A1\",\"message\":\"The vase arrived broken\"}");
        assertThat(r.status()).as(String.valueOf(r)).isEqualTo(WorkflowStatus.Status.COMPLETED);
        assertThat(r.result().path("category").asText()).isEqualTo("damage");
        assertThat(r.result().path("order").asText()).isEqualTo("A1");
        assertThat(r.result().path("refunded").asBoolean()).isTrue();

        WorkflowResult q = run("triage", "tri-2", "{\"orderId\":\"A2\",\"message\":\"When does it arrive?\"}");
        assertThat(q.result().path("category").asText()).isEqualTo("question");
        assertThat(q.result().path("refunded").asBoolean()).isFalse();

        WorkflowStatus st = await(runtime.workflows().status("tri-1"));
        assertThat(st.steps()).extracting(WorkflowStatus.Step::nodeId)
                .containsSubsequence("lookup", "classify", "route", "refund");
    }

    @Test
    void waitsForAPerson() {
        publish(spec("approve", "ask", """
                {"id":"ask","type":"human","role":"manager","title":"Approve the order","input":"input","next":"check"},
                {"id":"check","type":"decision","branches":[{"when":"state.ask.decision = 'APPROVE'","next":"ok"}],"otherwise":"no"},
                {"id":"ok","type":"end","result":"{'approved': true, 'by': state.ask.by}"},
                {"id":"no","type":"end","result":"{'approved': false}"}
                """));
        await(runtime.workflows().start("approve", "appr-1", Json.parse("{\"amount\":10}"), StartOptions.defaults()));
        PendingTask task = taskFor("manager", "appr-1");
        assertThat(task.task().title()).isEqualTo("Approve the order");
        assertThat(task.details().path("amount").asInt()).isEqualTo(10);
        assertThat(await(runtime.tasks().decide(task.task().taskId(), Decision.approve("maria"))).accepted()).isTrue();
        WorkflowResult r = await(runtime.workflows().awaitResult("appr-1", Duration.ofSeconds(5)));
        assertThat(r.result().path("approved").asBoolean()).isTrue();
        assertThat(r.result().path("by").asText()).isEqualTo("maria");
        assertThat(await(runtime.tasks().pending("manager"))).noneMatch(t -> t.task().taskId().contains("appr-1"));
    }

    @Test
    void timersAndEvents() {
        publish(spec("waits", "pause", """
                {"id":"pause","type":"timer","duration":"PT0.3S","next":"paid"},
                {"id":"paid","type":"event","event":"payment","correlation":"input.orderId","next":"done"},
                {"id":"done","type":"end","result":"state.paid"}
                """));
        await(runtime.workflows().start("waits", "wait-1", Json.parse("{\"orderId\":\"O-77\"}"), StartOptions.defaults()));
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.workflows().publishEvent("payment", "O-77",
                Json.object().put("amount", 99))) > 0);
        WorkflowResult r = await(runtime.workflows().awaitResult("wait-1", Duration.ofSeconds(5)));
        assertThat(r.result().path("amount").asInt()).isEqualTo(99);
    }

    @Test
    void anEventStepWhoseCorrelationGivesNoKeyFailsInsteadOfWaiting() {
        // No timeout on the step, so nothing else would end it. A failed expression is not retried.
        publish(spec("badkey", "paid", """
                {"id":"paid","type":"event","event":"payment","correlation":"$number(input.orderId)",
                 "retry":{"maxAttempts":3,"backoff":"PT0.01S"},"next":"done"},
                {"id":"done","type":"end"}
                """));
        publish(spec("nokey", "paid", """
                {"id":"paid","type":"event","event":"payment","correlation":"input.orderId","next":"done"},
                {"id":"done","type":"end"}
                """));
        publish(spec("caughtkey", "paid", """
                {"id":"paid","type":"event","event":"payment","correlation":"input.orderId","onError":"late","next":"done"},
                {"id":"late","type":"end","result":"{'late': true}"},
                {"id":"done","type":"end"}
                """));
        assertThat(run("badkey", "key-throws", "{\"orderId\":\"not a number\"}").failureKind()).isEqualTo("EXPRESSION");
        assertThat(run("nokey", "key-missing", "{}").failureKind()).isEqualTo("EXPRESSION");
        assertThat(run("nokey", "key-null", "{\"orderId\":null}").failureKind()).isEqualTo("EXPRESSION");
        assertThat(run("nokey", "key-object", "{\"orderId\":{\"id\":1}}").failureKind()).isEqualTo("EXPRESSION");
        assertThat(run("caughtkey", "key-caught", "{}").result().path("late").asBoolean()).isTrue();
    }

    @Test
    void externalTasksAreResentAfterACrashWithTheSameId() {
        publish(spec("robot", "pick", """
                {"id":"pick","type":"external","system":"robots","input":"{'sku': input.sku}","next":"done"},
                {"id":"done","type":"end","result":"state.pick"}
                """));
        await(runtime.workflows().start("robot", "rob-1", Json.parse("{\"sku\":\"S-1\"}"), StartOptions.defaults()));
        waitUntil(Duration.ofSeconds(5), () -> robotTasks.stream().anyMatch(t -> t.instanceId().equals("rob-1")));
        ExternalTask first = robotTasks.stream().filter(t -> t.instanceId().equals("rob-1")).findFirst().orElseThrow();
        assertThat(first.payload().path("sku").asText()).isEqualTo("S-1");

        runtime.workflows().simulateCrash("rob-1");
        waitUntil(Duration.ofSeconds(5), () -> robotTasks.stream().filter(t -> t.instanceId().equals("rob-1")).count() >= 2);
        assertThat(robotTasks.stream().filter(t -> t.instanceId().equals("rob-1")).map(ExternalTask::taskId).distinct())
                .hasSize(1);

        await(runtime.workflows().completeExternalTask(first.taskId(), Json.object().put("bin", 4)));
        WorkflowResult r = await(runtime.workflows().awaitResult("rob-1", Duration.ofSeconds(5)));
        assertThat(r.result().path("bin").asInt()).isEqualTo(4);
        assertThat(await(runtime.workflows().completeExternalTask(first.taskId(), Json.object())).accepted()).isFalse();
    }

    @Test
    void subflows() {
        publish(spec("child", "c1", """
                {"id":"c1","type":"tool","tool":"lookup","input":"{'x': input.x}","next":"end"},
                {"id":"end","type":"end","result":"{'doubled': input.x * 2}"}
                """));
        publish(spec("parent", "sub", """
                {"id":"sub","type":"subflow","workflow":"child","input":"{'x': input.n}","next":"end"},
                {"id":"end","type":"end","result":"{'fromChild': state.sub.doubled}"}
                """));
        WorkflowResult r = run("parent", "par-1", "{\"n\":21}");
        assertThat(r.status()).as(String.valueOf(r)).isEqualTo(WorkflowStatus.Status.COMPLETED);
        assertThat(r.result().path("fromChild").asInt()).isEqualTo(42);
    }

    @Test
    void retriesThenTakesTheErrorPath() {
        publish(spec("retry", "f", """
                {"id":"f","type":"tool","tool":"flaky","retry":{"maxAttempts":3,"backoff":"PT0.05S"},"next":"b"},
                {"id":"b","type":"tool","tool":"broken","retry":{"maxAttempts":2,"backoff":"PT0.05S"},"onError":"handled","next":"end"},
                {"id":"handled","type":"end","result":"{'handled': true, 'flaky': state.f.tool}"},
                {"id":"end","type":"end"}
                """));
        failuresLeft.put("flaky", 2);
        failuresLeft.put("broken", 1000);
        WorkflowResult r = run("retry", "ret-1", "{}");
        assertThat(r.status()).as(String.valueOf(r)).isEqualTo(WorkflowStatus.Status.COMPLETED);
        assertThat(r.result().path("handled").asBoolean()).isTrue();
        assertThat(r.result().path("flaky").asText()).isEqualTo("flaky");
        assertThat(toolCalls.get("flaky").get()).isEqualTo(3);
        assertThat(toolCalls.get("broken").get()).isEqualTo(2);
    }

    @Test
    void parallelBranchesJoin() {
        publish(spec("fan", "split", """
                {"id":"split","type":"parallel","paths":["a","b"],"join":"meet"},
                {"id":"a","type":"tool","tool":"lookup","input":"{'side':'a'}","next":"meet"},
                {"id":"b","type":"timer","duration":"PT0.2S","next":"b2"},
                {"id":"b2","type":"tool","tool":"notify","input":"{'side':'b'}","next":"meet"},
                {"id":"meet","type":"join","next":"end"},
                {"id":"end","type":"end","result":"{'a': state.a.input.side, 'b': state.b2.input.side}"}
                """));
        WorkflowResult r = run("fan", "fan-1", "{}");
        assertThat(r.status()).as(String.valueOf(r)).isEqualTo(WorkflowStatus.Status.COMPLETED);
        assertThat(r.result().path("a").asText()).isEqualTo("a");
        assertThat(r.result().path("b").asText()).isEqualTo("b");
    }

    @Test
    void compensatesFinishedStepsWhenALaterStepFails() {
        publish(spec("saga", "reserve", """
                {"id":"reserve","type":"tool","tool":"reserve","compensate":"undo","next":"charge"},
                {"id":"charge","type":"tool","tool":"broken","next":"end"},
                {"id":"undo","type":"tool","tool":"release","input":"{'reservation': state.reserve.key}"},
                {"id":"end","type":"end"}
                """));
        failuresLeft.put("broken", -1);
        int before = toolCalls.computeIfAbsent("release", k -> new AtomicInteger()).get();
        WorkflowResult r = run("saga", "saga-1", "{}");
        assertThat(r.status()).isEqualTo(WorkflowStatus.Status.FAILED);
        assertThat(toolCalls.get("release").get()).isEqualTo(before + 1);
        WorkflowStatus st = await(runtime.workflows().status("saga-1"));
        assertThat(st.steps()).anyMatch(s -> s.nodeId().equals("undo") && s.status().equals("FINISHED"));
    }

    @Test
    void anUnfinishedNonIdempotentToolStepGoesToAPerson() {
        CompletableFuture<JsonNode> hang = new CompletableFuture<>();
        ToolRegistry reg = runtime.services().tools;
        AtomicInteger calls = new AtomicInteger();
        reg.register(new Tool() {
            @Override
            public ToolDescriptor descriptor() {
                return new ToolDescriptor("ship", "ship", Json.parse("{\"type\":\"object\"}"), null, false, false, null);
            }

            @Override
            public CompletionStage<JsonNode> invoke(ToolInvocation inv) {
                calls.incrementAndGet();
                return hang;
            }
        });
        publish(spec("ship", "ship", """
                {"id":"ship","type":"tool","tool":"ship","timeout":"PT30S","next":"end"},
                {"id":"end","type":"end","result":"state.ship"}
                """));
        await(runtime.workflows().start("ship", "ship-1", Json.object(), StartOptions.defaults()));
        waitUntil(Duration.ofSeconds(5), () -> calls.get() == 1);
        runtime.workflows().simulateCrash("ship-1");
        PendingTask task = taskFor("operator", "ship-1");
        assertThat(calls.get()).isEqualTo(1);
        await(runtime.tasks().decide(task.task().taskId(), Decision.markDone(Json.object().put("tracking", "Z9"), "ops")));
        WorkflowResult r = await(runtime.workflows().awaitResult("ship-1", Duration.ofSeconds(5)));
        assertThat(r.result().path("tracking").asText()).isEqualTo("Z9");
    }

    @Test
    void runningInstancesKeepTheirVersion() {
        int v1 = publish(spec("pinned", "ask", """
                {"id":"ask","type":"human","role":"clerk","next":"end"},
                {"id":"end","type":"end","result":"{'v': 1}"}
                """));
        await(runtime.workflows().start("pinned", "pin-1", Json.object(), StartOptions.defaults()));
        PendingTask task = taskFor("clerk", "pin-1");
        int v2 = publish(spec("pinned", "ask", """
                {"id":"ask","type":"human","role":"clerk","next":"end"},
                {"id":"end","type":"end","result":"{'v': 2}"}
                """));
        assertThat(v2).isEqualTo(v1 + 1);
        await(runtime.tasks().decide(task.task().taskId(), Decision.complete(Json.object(), "clerk-1")));
        WorkflowResult r = await(runtime.workflows().awaitResult("pin-1", Duration.ofSeconds(5)));
        assertThat(r.result().path("v").asInt()).isEqualTo(1);
        assertThat(r.version()).isEqualTo(v1);

        await(runtime.workflows().start("pinned", "pin-2", Json.object(), StartOptions.defaults()));
        PendingTask t2 = taskFor("clerk", "pin-2");
        await(runtime.tasks().decide(t2.task().taskId(), Decision.complete(Json.object(), "clerk-1")));
        assertThat(await(runtime.workflows().awaitResult("pin-2", Duration.ofSeconds(5))).result().path("v").asInt())
                .isEqualTo(2);
    }

    @Test
    void validationNamesTheProblemNodes() {
        ValidationResult v = runtime.workflows().validate(Json.parse(spec("bad", "a", """
                {"id":"a","type":"tool","tool":"no_such_tool","next":"b"},
                {"id":"b","type":"agent","agent":"nobody","next":"zzz"},
                {"id":"c","type":"decision","branches":[{"when":"state.x = ","next":"a"}],"otherwise":"a"}
                """)));
        assertThat(v.valid()).isFalse();
        String all = String.join("\n", v.errors());
        assertThat(all).contains("a: no tool named no_such_tool")
                .contains("b: no agent named nobody")
                .contains("zzz")
                .contains("no end node");
        assertThat(String.join("\n", v.warnings())).contains("c: cannot be reached");
        PublishResult p = await(runtime.workflows().publish(Json.parse(spec("bad", "a", "{\"id\":\"a\",\"type\":\"end\"}"))
                .deepCopy(), "test"));
        assertThat(p.published()).isTrue();
    }

    @Test
    void refusesInputThatDoesNotMatchTheSchema() {
        publish(spec("typed", "end", "{\"id\":\"end\",\"type\":\"end\"}",
                "{\"type\":\"object\",\"required\":[\"orderId\"]}"));
        assertThatThrownBy(() -> await(runtime.workflows().start("typed", "typed-1", Json.object(), StartOptions.defaults())))
                .hasMessageContaining("input schema");
        assertThat(run("typed", "typed-2", "{\"orderId\":\"x\"}").status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
    }

    @Test
    void cancelClosesOpenTasks() {
        publish(spec("cancel", "ask", """
                {"id":"ask","type":"human","role":"cancel-role","next":"end"},
                {"id":"end","type":"end"}
                """));
        await(runtime.workflows().start("cancel", "can-1", Json.object(), StartOptions.defaults()));
        taskFor("cancel-role", "can-1");
        assertThat(await(runtime.workflows().cancel("can-1", "ops", "duplicate order")).accepted()).isTrue();
        assertThat(await(runtime.workflows().awaitResult("can-1", Duration.ofSeconds(5))).status())
                .isEqualTo(WorkflowStatus.Status.CANCELLED);
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.tasks().pending("cancel-role")).isEmpty());
    }

    @Test
    void replaysAWorkflowRun() {
        publish(spec("replayme", "classify", """
                {"id":"classify","type":"agent","agent":"classifier","input":"input.message","next":"route"},
                {"id":"route","type":"decision","branches":[{"when":"state.classify.category = 'damage'","next":"a"}],"otherwise":"b"},
                {"id":"a","type":"end","result":"'damage'"},
                {"id":"b","type":"end","result":"'other'"}
                """));
        run("replayme", "rp-1", "{\"message\":\"It is broken\"}");
        ReplayReport report = await(runtime.replay().runReplayWorkflow("rp-1", com.provenmap.kin.replay.ReplayOptions.sameModel()));
        assertThat(report.steps()).isNotEmpty();
        assertThat(report.notes().toString()).doesNotContain("differs");
        assertThat(Replay.PersistenceIds.workflow("rp-1")).isEqualTo("kin-workflow|rp-1");
    }
}
