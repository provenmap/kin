package com.provenmap.kin.vda5050;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.Kin;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.robot.RobotView;
import com.provenmap.kin.workflow.PublishResult;
import com.provenmap.kin.workflow.StartOptions;
import com.provenmap.kin.workflow.WorkflowResult;
import com.provenmap.kin.workflow.WorkflowStatus;
import com.typesafe.config.ConfigFactory;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.cluster.MemberStatus;
import org.apache.pekko.cluster.typed.Cluster;
import org.apache.pekko.cluster.typed.Join;
import org.apache.pekko.persistence.testkit.PersistenceTestKitPlugin;
import org.apache.pekko.persistence.testkit.PersistenceTestKitSnapshotPlugin;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Robot infrastructure phase 4: a simulated VDA 5050 AGV takes an order from a task node and its state closes the
 * step. The broker is {@link InMemoryMqtt}; {@link Vda5050BrokerTest} runs the same exchange over a real one.
 */
class Vda5050ConnectorTest {

    static final Duration MAX = Duration.ofSeconds(10);
    static ActorTestKit kit;
    static Kin runtime;
    static InMemoryMqtt broker;
    static SimulatedAgv a1, a2, a3, a4, a5;

    static com.typesafe.config.Config config() {
        return ConfigFactory.parseString("""
                pekko.actor.provider = cluster
                pekko.remote.artery.canonical.hostname = 127.0.0.1
                pekko.remote.artery.canonical.port = 0
                pekko.cluster.jmx.multi-mbeans-in-same-jvm = on
                pekko.cluster.sharding.distributed-data.durable.keys = []
                pekko.cluster.downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
                pekko.loggers = ["org.apache.pekko.event.slf4j.Slf4jLogger"]
                pekko.logging-filter = "org.apache.pekko.event.slf4j.Slf4jLoggingFilter"
                pekko.loglevel = INFO
                pekko.coordinated-shutdown.exit-jvm = off
                kin.query-plugin-id = "pekko.persistence.testkit.query"
                kin.ask-timeout = 5s
                kin.robot-offline-queue-limit = 5s
                kin.robot-send-retry-interval = 150ms
                kin.task-wait-interval = 100ms
                """)
                .withFallback(PersistenceTestKitPlugin.getInstance().config())
                .withFallback(PersistenceTestKitSnapshotPlugin.config())
                .withFallback(ConfigFactory.load());
    }

    static ActorTestKit startKit() {
        ActorTestKit k = ActorTestKit.create(config());
        Cluster cluster = Cluster.get(k.system());
        cluster.manager().tell(Join.create(cluster.selfMember().address()));
        waitUntil(() -> cluster.selfMember().status() == MemberStatus.up());
        return k;
    }

    static void publishFlow(Kin kin, String capability) {
        PublishResult r = await(kin.workflows().publish(Json.parse("""
                {"schemaVersion":"1","id":"%s-flow","start":"move","nodes":[
                  {"id":"move","type":"task","assignTo":{"capability":"%s","kinds":["robot"],"waitForFree":true},
                   "input":"input","timeout":"PT20S","retry":{"maxAttempts":3,"backoff":"PT0.1S"},"next":"done"},
                  {"id":"done","type":"end","result":"state.move"}]}""".formatted(capability, capability)), "test"));
        assertThat(r.published()).as(r.validation().toString()).isTrue();
    }

    @BeforeAll
    static void start() {
        kit = startKit();
        broker = new InMemoryMqtt();
        Vda5050Connector connector = Vda5050Connector.builder(broker.link())
                .agv(Vda5050.Agv.of("agv-1", "acme", "0001", "v-move"))
                .agv(Vda5050.Agv.of("agv-2", "acme", "0002", "v-fault"))
                .agv(Vda5050.Agv.of("agv-3", "acme", "0003", "v-fault"))
                .agv(Vda5050.Agv.of("agv-4", "acme", "0004", "v-pause", "v-bad"))
                .agv(Vda5050.Agv.of("agv-5", "acme", "0005", "v-deaf"))
                .acceptTimeout(Duration.ofMillis(300))
                .silenceLimit(Duration.ofSeconds(30))
                .build();
        runtime = Kin.builder(kit.system())
                .modelGateway(new ScriptedModelGateway(r -> ScriptedModelGateway.reply(r, "ok")))
                .fleet(Vda5050.type("agv"), connector)
                .start();
        for (String cap : List.of("v-move", "v-fault", "v-pause", "v-bad", "v-deaf")) publishFlow(runtime, cap);
        Duration step = Duration.ofMillis(60);
        a1 = new SimulatedAgv(broker.link(), "acme", "0001", step);
        a2 = new SimulatedAgv(broker.link(), "acme", "0002", step);
        a3 = new SimulatedAgv(broker.link(), "acme", "0003", step);
        a4 = new SimulatedAgv(broker.link(), "acme", "0004", Duration.ofMillis(250));
        a5 = new SimulatedAgv(broker.link(), "acme", "0005", step);
        waitUntil(() -> await(runtime.robots().all()).stream().allMatch(RobotView::online));
    }

    @AfterAll
    static void stop() {
        for (SimulatedAgv a : List.of(a1, a2, a3, a4, a5)) a.close();
        kit.shutdownTestKit();
        broker.close();
    }

    static <T> T await(CompletionStage<T> stage) {
        try {
            return stage.toCompletableFuture().get(15, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    static void waitUntil(BooleanSupplier condition) {
        long deadline = System.nanoTime() + MAX.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
        throw new AssertionError("Condition not met within " + MAX);
    }

    static JsonNode route(String... nodeIds) {
        var input = Json.object();
        var nodes = input.putArray("nodes");
        for (String id : nodeIds) {
            var n = nodes.addObject().put("nodeId", id);
            n.putArray("actions").addObject().put("actionId", "pick-" + id).put("actionType", "pick").put("blockingType", "HARD");
        }
        return input;
    }

    @Test
    void anAgvTakesAnOrderFromATaskNodeAndItsStateClosesTheStep() {
        await(runtime.workflows().start("v-move-flow", "v-move-1", route("dock-1", "rack-7"), StartOptions.defaults()));
        WorkflowResult r = await(runtime.workflows().awaitResult("v-move-1", MAX));
        assertThat(r.status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
        assertThat(r.result().path("by").asText()).isEqualTo("robot:agv-1");
        assertThat(r.result().path("data").path("lastNodeId").asText()).isEqualTo("rack-7");
        assertThat(r.result().path("data").path("actionResults")).hasSize(2);
        // Each node reached is a milestone.
        assertThat(r.result().path("milestones")).extracting(m -> m.path("detail").path("lastNodeId").asText())
                .contains("dock-1");

        JsonNode order = a1.ordersTaken().get(0);
        assertThat(order.path("version").asText()).isEqualTo("2.0.0");
        assertThat(order.path("manufacturer").asText()).isEqualTo("acme");
        assertThat(order.path("serialNumber").asText()).isEqualTo("0001");
        assertThat(order.path("orderUpdateId").asInt()).isZero();
        assertThat(order.path("nodes")).hasSize(2);
        assertThat(order.path("nodes").get(1).path("sequenceId").asInt()).isEqualTo(2);
        assertThat(order.path("nodes").get(0).path("released").asBoolean()).isTrue();
        assertThat(Vda5050Connector.taskOf(order.path("orderId").asText())).isNotNull();

        // The robot's state is the AGV's last state message.
        RobotView view = await(runtime.robots().view("agv-1"));
        assertThat(view.state().path("batteryState").path("batteryCharge").asDouble()).isEqualTo(80.0);
        assertThat(view.state().path("operatingMode").asText()).isEqualTo("AUTOMATIC");
        assertThat(view.state().has("nodeStates")).isFalse();
    }

    @Test
    void aFailedActionIsAFaultAndTheTaskGoesToAnotherAgv() {
        a2.failNextAction("pick");
        a3.failNextAction("no-such-action");
        await(runtime.workflows().start("v-fault-flow", "v-fault-1", route("rack-1"), StartOptions.defaults()));
        WorkflowResult r = await(runtime.workflows().awaitResult("v-fault-1", MAX));
        assertThat(r.status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
        assertThat(r.result().path("by").asText()).isEqualTo("robot:agv-3");
        assertThat(a2.ordersTaken()).hasSize(1);
        assertThat(a3.ordersTaken()).hasSize(1);
    }

    @Test
    void pauseResumeAndCancelBecomeInstantActionsAndBadInputFailsTheTask() {
        await(runtime.workflows().start("v-pause-flow", "v-pause-1", route("n1", "n2", "n3"), StartOptions.defaults()));
        waitUntil(() -> a4.ordersTaken().size() == 1);
        await(runtime.robots().pause("agv-4"));
        waitUntil(() -> a4.instantActions().contains("startPause"));
        waitUntil(() -> await(runtime.robots().view("agv-4")).state().path("paused").asBoolean());
        assertThat(await(runtime.workflows().status("v-pause-1")).status()).isEqualTo(WorkflowStatus.Status.RUNNING);

        await(runtime.robots().resume("agv-4"));
        waitUntil(() -> a4.instantActions().contains("stopPause"));
        assertThat(await(runtime.workflows().awaitResult("v-pause-1", MAX)).status()).isEqualTo(WorkflowStatus.Status.COMPLETED);

        // An input with no route cannot become an order: the task fails for good and nothing is published.
        await(runtime.workflows().start("v-bad-flow", "v-bad-1", Json.object().put("rack", "R-1"), StartOptions.defaults()));
        WorkflowResult bad = await(runtime.workflows().awaitResult("v-bad-1", MAX));
        assertThat(bad.status()).isEqualTo(WorkflowStatus.Status.FAILED);
        assertThat(bad.failureKind()).isEqualTo("ROBOT_FAILED");
        assertThat(a4.ordersTaken()).hasSize(1);

        // Cancelling the workflow cancels the order on the AGV.
        await(runtime.workflows().start("v-pause-flow", "v-pause-2", route("n1", "n2", "n3", "n4", "n5", "n6"), StartOptions.defaults()));
        waitUntil(() -> a4.ordersTaken().size() == 2);
        await(runtime.workflows().cancel("v-pause-2", "test", "no longer needed"));
        waitUntil(() -> a4.instantActions().contains("cancelOrder"));
    }

    @Test
    void anOrderTheAgvDoesNotShowInItsStateIsSentAgainWithTheSameOrderId() {
        a5.deaf(true);
        List<JsonNode> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        broker.link().subscribe("uagv/v2/acme/0005/order", 0, (topic, payload) ->
                seen.add(Json.parse(new String(payload, java.nio.charset.StandardCharsets.UTF_8))));
        await(runtime.workflows().start("v-deaf-flow", "v-deaf-1", route("rack-9"), StartOptions.defaults()));
        waitUntil(() -> seen.size() >= 3);
        assertThat(seen).extracting(o -> o.path("orderId").asText()).containsOnly(seen.get(0).path("orderId").asText());
        assertThat(await(runtime.robots().view("agv-5")).taskStatus()).isEqualTo("QUEUED");

        a5.deaf(false);
        WorkflowResult r = await(runtime.workflows().awaitResult("v-deaf-1", MAX));
        assertThat(r.status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
        assertThat(a5.ordersTaken()).hasSize(1);
    }

    @Test
    void theOrderIdCarriesTheTaskId() {
        assertThat(Vda5050Connector.taskOf("inst-1/move#1/a0")).isEqualTo("inst-1/move#1");
        assertThat(Vda5050Connector.taskOf("inst-1/a12")).isEqualTo("inst-1");
        assertThat(Vda5050Connector.taskOf("some-other-order")).isNull();
        assertThat(Vda5050Connector.taskOf("x/abc")).isNull();
    }
}
