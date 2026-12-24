package com.provenmap.durableagents.viewer;

import com.fasterxml.jackson.databind.JsonNode;
import com.typesafe.config.ConfigFactory;
import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ScriptedModelGateway;
import com.provenmap.durableagents.tool.ToolRegistry;
import com.provenmap.durableagents.workflow.StartOptions;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.cluster.MemberStatus;
import org.apache.pekko.cluster.typed.Cluster;
import org.apache.pekko.cluster.typed.Join;
import org.apache.pekko.http.javadsl.ServerBinding;
import org.apache.pekko.persistence.testkit.PersistenceTestKitPlugin;
import org.apache.pekko.persistence.testkit.PersistenceTestKitSnapshotPlugin;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static com.provenmap.durableagents.model.ScriptedModelGateway.reply;
import static org.assertj.core.api.Assertions.assertThat;

class DevViewerTest {

    static ActorTestKit kit;
    static DurableAgents runtime;
    static ServerBinding binding;
    static String base;
    static final HandStarted controls = new HandStarted();
    static final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void start() throws Exception {
        kit = ActorTestKit.create(ConfigFactory.parseString("""
                pekko.actor.provider = cluster
                pekko.remote.artery.canonical.hostname = 127.0.0.1
                pekko.remote.artery.canonical.port = 0
                pekko.cluster.jmx.multi-mbeans-in-same-jvm = on
                pekko.cluster.sharding.distributed-data.durable.keys = []
                pekko.loggers = ["org.apache.pekko.event.slf4j.Slf4jLogger"]
                pekko.logging-filter = "org.apache.pekko.event.slf4j.Slf4jLoggingFilter"
                durable-agents.query-plugin-id = "pekko.persistence.testkit.query"
                """).withFallback(PersistenceTestKitPlugin.getInstance().config())
                .withFallback(PersistenceTestKitSnapshotPlugin.config()).withFallback(ConfigFactory.load()));
        Cluster cluster = Cluster.get(kit.system());
        cluster.manager().tell(Join.create(cluster.selfMember().address()));
        long deadline = System.currentTimeMillis() + 10_000;
        while (cluster.selfMember().status() != MemberStatus.up() && System.currentTimeMillis() < deadline) Thread.sleep(25);
        runtime = DurableAgents.builder(kit.system())
                .extension(com.provenmap.durableagents.governance.Governance.extension())
                .modelGateway(new ScriptedModelGateway(r -> reply(r, "Hello " + ScriptedModelGateway.lastUserText(r))))
                .tools(new ToolRegistry())
                .agent(AgentDefinition.builder("greeter", "1").prompt("greet", "1", "Greet people.").model("m").build())
                .start();
        binding = DevViewer.start(runtime, DevViewer.Options.local(0).withDemoMode(true).withTitle("Test").withPayloads(true),
                        controls)
                .toCompletableFuture().get(10, TimeUnit.SECONDS);
        base = "http://127.0.0.1:" + binding.localAddress().getPort() + "/";
    }

    /** Offers one piece of work to start by hand, as an application would. */
    static final class HandStarted implements DemoControls {
        @Override
        public List<Start> starts() {
            return List.of(new Start("hi", "Say hello", "The greeter answers.", "One agent, one answer."));
        }

        @Override
        public java.util.concurrent.CompletionStage<Started> start(String name) {
            runtime.agents().ask("greeter", "by-hand", "Lin");
            return CompletableFuture.completedFuture(new Started("Lin says hello", "session", "greeter|by-hand"));
        }

        boolean answers = true;

        @Override
        public boolean answersTasks() {
            return answers;
        }

        @Override
        public java.util.Map<String, String> agentIcons() {
            return java.util.Map.of("greeter", "chat");
        }

        @Override
        public List<String> workflows() {
            return List.of("map-only", "not-published");
        }
    }

    @AfterAll
    static void stop() {
        binding.unbind().toCompletableFuture().join();
        kit.shutdownTestKit();
    }

    static HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    static JsonNode getJson(String path) throws Exception {
        HttpResponse<String> r = get(path);
        assertThat(r.statusCode()).as(path + ": " + r.body()).isEqualTo(200);
        return Json.parse(r.body());
    }

    @Test
    void servesThePageAndTheData() throws Exception {
        // Listen to the live feed before anything happens.
        List<String> streamed = new CopyOnWriteArrayList<>();
        CompletableFuture<HttpResponse<InputStream>> stream = http.sendAsync(HttpRequest.newBuilder(URI.create(base + "api/stream")).build(),
                HttpResponse.BodyHandlers.ofInputStream());
        HttpResponse<InputStream> sse = stream.get(5, TimeUnit.SECONDS);
        assertThat(sse.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(sse.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) if (line.startsWith("data:")) streamed.add(line);
            } catch (Exception ignored) {
                // Closed at the end of the test.
            }
        });
        reader.setDaemon(true);
        reader.start();
        Thread.sleep(300);

        runtime.agents().ask("greeter", "v-1", "Ada").toCompletableFuture().get(10, TimeUnit.SECONDS);
        runtime.workflows().publish(Json.parse("""
                {"schemaVersion":"1","id":"hello","start":"g","nodes":[
                  {"id":"g","type":"agent","agent":"greeter","input":"input.name","next":"wait"},
                  {"id":"wait","type":"human","role":"viewer-test","next":"end"},
                  {"id":"end","type":"end"}]}"""), "test").toCompletableFuture().get(5, TimeUnit.SECONDS);
        runtime.workflows().start("hello", "hello-1", Json.object().put("name", "Grace"), StartOptions.defaults())
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        long deadline = System.currentTimeMillis() + 5000;
        while (runtime.tasks().pending("viewer-test").toCompletableFuture().get().isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }

        HttpResponse<String> page = get("");
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("dev viewer");
        assertThat(get("app.js").body()).contains("startRouter");
        for (String module : List.of("ui", "router", "floor", "workmap", "run", "icons", "costs", "workflow", "timeline", "drawer", "session", "participants", "replay", "calls")) {
            HttpResponse<String> js = get("js/" + module + ".js");
            assertThat(js.statusCode()).as(module).isEqualTo(200);
            assertThat(js.headers().firstValue("Content-Type").orElse("")).contains("javascript");
        }
        assertThat(get("js/workflow.js").body()).contains("drawGraph");
        assertThat(get("js/app.css").statusCode()).isEqualTo(404);
        assertThat(get("js/Missing.js").statusCode()).isEqualTo(404);
        assertThat(get("app.css").headers().firstValue("Content-Type").orElse("")).startsWith("text/css");

        JsonNode info = getJson("api/info");
        assertThat(info.path("demoMode").asBoolean()).isTrue();

        JsonNode wf = getJson("api/workflows/hello-1");
        assertThat(wf.path("status").path("status").asText()).isEqualTo("RUNNING");
        assertThat(wf.path("spec").path("nodes").size()).isEqualTo(3);
        assertThat(wf.path("status").path("active").get(0).path("nodeId").asText()).isEqualTo("wait");

        JsonNode wfEvents = getJson("api/workflows/hello-1/events");
        assertThat(wfEvents.get(0).path("type").asText()).isEqualTo("WorkflowStarted");

        JsonNode timeline = getJson("api/sessions/greeter/v-1/events");
        assertThat(timeline.toString()).contains("ModelCallFinished").contains("TurnCompleted").doesNotContain("Ada");

        // The transcript resolves payloads when the viewer shows them: the input "Ada" comes back.
        JsonNode transcript = getJson("api/sessions/greeter/v-1/transcript");
        assertThat(transcript.path("payloadsShown").asBoolean()).isTrue();
        assertThat(transcript.path("payloads").toString()).contains("Ada");
        String inputRef = null;
        for (JsonNode e : transcript.path("events")) if ("TurnStarted".equals(e.path("type").asText())) inputRef = e.path("inputRef").asText();
        assertThat(transcript.path("payloads").path(inputRef).toString()).contains("Ada");

        // One step of the workflow: its events, and its input resolved.
        String firstStep = wf.path("status").path("steps").get(0).path("stepKey").asText();
        JsonNode step = getJson("api/workflows/hello-1/steps/" + java.net.URLEncoder.encode(firstStep, StandardCharsets.UTF_8));
        assertThat(step.path("events").get(0).path("type").asText()).isEqualTo("StepStarted");
        assertThat(step.path("payloads").toString()).contains("Grace");
        assertThat(getJson("api/info").path("showPayloads").asBoolean()).isTrue();

        assertThat(getJson("api/workflows").toString()).contains("hello-1");
        assertThat(getJson("api/sessions").toString()).contains("greeter|v-1");

        JsonNode cluster = getJson("api/cluster");
        assertThat(cluster.path("members").size()).isEqualTo(1);

        // The floor: counters, 15 minutes of ten-second buckets, and live entities with their node and state.
        JsonNode overview = getJson("api/overview");
        assertThat(overview.path("members").size()).isEqualTo(1);
        assertThat(overview.path("counters").path("workflowsRunning").asInt()).isEqualTo(1);
        assertThat(overview.path("counters").path("tasksWaiting").asInt()).isEqualTo(1);
        assertThat(overview.path("counters").path("tokensPerMinute").asLong()).isGreaterThan(0);
        assertThat(overview.path("series").path("spendToday").size()).isEqualTo(90);
        JsonNode hello = null;
        for (JsonNode e : overview.path("entities")) if ("hello-1".equals(e.get(1).asText())) hello = e;
        assertThat(hello).isNotNull();
        assertThat(hello.get(0).asText()).isEqualTo("w");
        assertThat(hello.get(2).asText()).isEqualTo(info.path("node").asText());
        assertThat(hello.get(3).asText()).isEqualTo("waiting");

        // The work map: the application started hello, hello handed a step to greeter and a task to a role inbox.
        String flows = getJson("api/flows?window=5m").path("edges").toString();
        assertThat(flows).contains("\"from\":\"app:application\",\"to\":\"workflow:hello\"")
                .contains("\"from\":\"workflow:hello\",\"to\":\"agent:greeter\"")
                .contains("\"from\":\"workflow:hello\",\"to\":\"role:viewer-test\"");
        JsonNode journey = getJson("api/flows?instance=hello-1");
        assertThat(journey.path("flows").get(0).path("to").asText()).isEqualTo("workflow:hello");
        assertThat(journey.path("flows").size()).isGreaterThanOrEqualTo(3);

        JsonNode agents = getJson("api/agents");
        assertThat(agents.path("agents").get(0).path("type").asText()).isEqualTo("greeter");
        assertThat(agents.path("agents").get(0).path("tokensToday").asLong()).isGreaterThan(0);
        assertThat(agents.path("agents").get(0).path("paused").asBoolean()).isFalse();

        // Phase 4: a turn's calls, failover, and the scenario panel's endpoints.
        String turnId = getJson("api/sessions/greeter/v-1/events").get(0).path("turnId").asText();
        JsonNode calls = getJson("api/sessions/greeter/v-1/turns/" + java.net.URLEncoder.encode(turnId, java.nio.charset.StandardCharsets.UTF_8) + "/calls");
        assertThat(calls.path("agentType").asText()).isEqualTo("greeter");
        assertThat(calls.path("status").asText()).isEqualTo("completed");
        assertThat(calls.path("items").get(0).path("kind").asText()).isEqualTo("model");
        JsonNode failover = getJson("api/failover");
        assertThat(failover.path("moved").asInt()).isZero();
        assertThat(failover.path("stepsRedone").asInt()).isZero();
        assertThat(getJson("api/failover?workflow=hello-1").size()).isZero();
        assertThat(getJson("api/demo/traffic").path("perMinute").asDouble()).isEqualTo(-1);
        assertThat(post("api/demo/traffic", "{\"perMinute\":10}").statusCode()).isEqualTo(501);
        assertThat(getJson("api/demo/scenarios").toString()).contains("out-of-budget", "replay");
        assertThat(post("api/demo/scenario", "{\"name\":\"nope\"}").statusCode()).isEqualTo(404);
        HttpResponse<String> budget = post("api/demo/scenario", "{\"name\":\"out-of-budget\"}");
        assertThat(budget.body()).contains("greeter's daily budget is now");
        assertThat(getJson("api/agents").path("agents").get(0).path("dailySpendBudget").asText()).isEqualTo(DevViewer.DEMO_DAILY_SPEND);
        assertThat(post("api/demo/scenario", "{\"name\":\"restore-budget\"}").body()).contains("policy budget is removed");
        assertThat(getJson("api/agents").path("agents").get(0).path("dailySpendBudget").isNull()).isTrue();

        HttpResponse<String> replay = http.send(HttpRequest.newBuilder(URI.create(base + "api/replays"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"target\":\"session\",\"agentType\":\"greeter\",\"sessionId\":\"v-1\",\"mode\":\"step\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
        String reportId = Json.parse(replay.body()).path("id").asText();
        assertThat(getJson("api/replays").toString()).contains(reportId);
        assertThat(getJson("api/replays/" + reportId).path("compared").asInt()).isEqualTo(1);

        HttpResponse<String> selfStop = http.send(HttpRequest.newBuilder(URI.create(base + "api/demo/stop-node"))
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(Json.object().put("address", info.path("node").asText()))))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(selfStop.statusCode()).isEqualTo(400);

        deadline = System.currentTimeMillis() + 3000;
        while (streamed.stream().noneMatch(s -> s.contains("StepStarted")) && System.currentTimeMillis() < deadline) Thread.sleep(50);
        assertThat(streamed).anyMatch(s -> s.contains("TurnCompleted"));
        assertThat(streamed).anyMatch(s -> s.contains("StepStarted"));
        assertThat(getJson("api/recent").size()).isGreaterThan(3);
    }

    @Test
    void drawsTheWholeMapBeforeAnyWorkMoves() throws Exception {
        runtime.workflows().publish(Json.parse("""
                {"schemaVersion":"1","id":"map-only","start":"g","nodes":[
                  {"id":"g","type":"agent","name":"Greet","agent":"greeter","input":"input.name","next":"check"},
                  {"id":"check","type":"human","name":"Check it","role":"map-test","next":"end"},
                  {"id":"end","type":"end"}]}"""), "test").toCompletableFuture().get(5, TimeUnit.SECONDS);
        JsonNode map = getJson("api/topology");
        assertThat(map.path("nodes").findValuesAsText("id"))
                .contains("app:application", "workflow:map-only", "agent:greeter", "role:map-test")
                .doesNotContain("workflow:not-published");
        assertThat(map.path("edges").toString())
                .contains("{\"from\":\"app:application\",\"to\":\"workflow:map-only\"")
                .contains("{\"from\":\"workflow:map-only\",\"to\":\"agent:greeter\",\"why\":[\"Greet\"]}")
                .contains("{\"from\":\"workflow:map-only\",\"to\":\"role:map-test\",\"why\":[\"Check it\"]}");
        for (JsonNode n : map.path("nodes")) {
            if ("agent:greeter".equals(n.path("id").asText())) assertThat(n.path("icon").asText()).isEqualTo("chat");
        }
        assertThat(map.path("steps").path("map-only").path("check").path("type").asText()).isEqualTo("human");
    }

    @Test
    void startsWorkByHandAndAnswersItsTask() throws Exception {
        assertThat(getJson("api/info").path("firstView").asText()).isEqualTo("map");
        assertThat(getJson("api/demo/starts").get(0).path("label").asText()).isEqualTo("Say hello");
        assertThat(getJson("api/demo/starts").get(0).path("description").asText()).isEqualTo("One agent, one answer.");
        assertThat(post("api/demo/start", "{\"name\":\"nope\"}").statusCode()).isEqualTo(404);
        JsonNode started = Json.parse(post("api/demo/start", "{\"name\":\"hi\"}").body());
        assertThat(started.path("entityId").asText()).isEqualTo("greeter|by-hand");

        runtime.workflows().publish(Json.parse("""
                {"schemaVersion":"1","id":"ask-me","start":"ok","nodes":[
                  {"id":"ok","type":"human","role":"by-hand","input":"{'amount': input.amount}","next":"end"},
                  {"id":"end","type":"end","result":"{'decision': state.ok.decision}"}]}"""), "test").toCompletableFuture().get(5, TimeUnit.SECONDS);
        runtime.workflows().start("ask-me", "ask-1", Json.object().put("amount", 70), StartOptions.defaults())
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        JsonNode task = null;
        long deadline = System.currentTimeMillis() + 5000;
        while (task == null && System.currentTimeMillis() < deadline) {
            for (JsonNode t : getJson("api/demo/tasks")) if ("by-hand".equals(t.path("role").asText())) task = t;
            if (task == null) Thread.sleep(50);
        }
        assertThat(task).isNotNull();
        assertThat(task.path("details").path("amount").asInt()).isEqualTo(70);
        String id = task.path("taskId").asText();
        assertThat(post("api/demo/decide", "{\"taskId\":\"" + id + "\"}").statusCode()).isEqualTo(400);
        assertThat(post("api/demo/decide", "{\"taskId\":\"nonsense\",\"approve\":true}").statusCode()).isEqualTo(400);
        String yes = "{\"taskId\":\"" + id + "\",\"approve\":true}";
        // Demo mode alone does not allow it: the application has to turn it on.
        assertThat(DemoControls.NONE.answersTasks()).isFalse();
        controls.answers = false;
        try {
            assertThat(post("api/demo/decide", yes).statusCode()).isEqualTo(403);
            assertThat(getJson("api/info").path("answersTasks").asBoolean()).isFalse();
        } finally {
            controls.answers = true;
        }
        assertThat(Json.parse(post("api/demo/decide", yes).body()).path("done").asBoolean()).isTrue();
        var result = runtime.workflows().awaitResult("ask-1", Duration.ofSeconds(5)).toCompletableFuture().get(6, TimeUnit.SECONDS);
        assertThat(Json.toJson(result).toString()).contains("APPROVE");
        assertThat(getJson("api/workflows/ask-1/events").toString() + getJson("api/workflows/ask-1/steps/"
                + java.net.URLEncoder.encode(getJson("api/workflows/ask-1").path("status").path("steps").get(0).path("stepKey").asText(), StandardCharsets.UTF_8)))
                .contains("Approved in the dev viewer");
        assertThat(Json.parse(post("api/demo/decide", yes).body()).path("done").asBoolean()).isFalse();
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
