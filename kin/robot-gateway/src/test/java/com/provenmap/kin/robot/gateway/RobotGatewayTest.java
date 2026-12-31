package com.provenmap.kin.robot.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.Kin;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.participant.ParticipantId;
import com.provenmap.kin.robot.RobotType;
import com.provenmap.kin.robot.RobotView;
import com.provenmap.kin.robot.gateway.GatewayTestSupport.TestRobot;
import com.provenmap.kin.robot.gateway.v1.Command;
import com.provenmap.kin.robot.gateway.v1.TaskUpdate;
import com.provenmap.kin.workflow.PublishResult;
import com.provenmap.kin.workflow.StartOptions;
import com.provenmap.kin.workflow.WorkflowResult;
import com.provenmap.kin.workflow.WorkflowStatus;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.cluster.MemberStatus;
import org.apache.pekko.cluster.typed.Cluster;
import org.apache.pekko.cluster.typed.Join;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static com.provenmap.kin.robot.gateway.GatewayTestSupport.await;
import static com.provenmap.kin.robot.gateway.GatewayTestSupport.sleep;
import static com.provenmap.kin.robot.gateway.GatewayTestSupport.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;

/** Robot infrastructure phase 1: a robot that speaks RobotLink over gRPC, on one node. */
class RobotGatewayTest {

    static ActorTestKit kit;
    static Kin runtime;
    static RobotGateway gateway;
    static Server server;
    static ManagedChannel channel;

    @BeforeAll
    static void start() throws Exception {
        kit = ActorTestKit.create(GatewayTestSupport.config());
        Cluster cluster = Cluster.get(kit.system());
        cluster.manager().tell(Join.create(cluster.selfMember().address()));
        waitUntil(Duration.ofSeconds(10), () -> cluster.selfMember().status() == MemberStatus.up());
        gateway = RobotGateway.create(RobotAuthenticator.tokens(Map.of("G1", "t-g1", "G2", "t-g2", "G3", "t-g3",
                        "G4", "t-g4", "G5", "t-g5", "G6", "t-g6")))
                .heartbeatInterval(Duration.ofMillis(200)).ackTimeout(Duration.ofMillis(300));
        RobotType<JsonNode, JsonNode> amr = GatewayFleets.json("amr",
                (state, capability) -> state.path("battery").asInt(100) >= 20);
        runtime = Kin.builder(kit.system())
                .modelGateway(new ScriptedModelGateway(r -> ScriptedModelGateway.reply(r, "ok")))
                .fleet(amr, gateway.connector(amr))
                .start();
        gateway.attach(runtime);
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).addService(gateway.service()).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
        for (String cap : List.of("gw-inspect", "gw-retry")) {
            PublishResult r = await(runtime.workflows().publish(Json.parse("""
                    {"schemaVersion":"1","id":"%s-flow","start":"work","nodes":[
                      {"id":"work","type":"task","assignTo":{"capability":"%s","kinds":["robot"]},
                       "input":"{'rack': input.rack}",
                       "retry":{"maxAttempts":3,"backoff":"PT0.1S"},"next":"done"},
                      {"id":"done","type":"end","result":"state.work"}]}""".formatted(cap, cap)), "test"));
            assertThat(r.published()).as(r.validation().toString()).isTrue();
        }
    }

    @AfterAll
    static void stop() {
        channel.shutdownNow();
        server.shutdownNow();
        kit.shutdownTestKit();
    }

    static RobotView view(String id) {
        return await(runtime.robots().view(id));
    }

    @Test
    void aRobotThatConnectsIsEnrolledTakesATaskAndItsDoneUpdateIsAcknowledged() {
        try (TestRobot robot = new TestRobot(channel, "G1", "amr", "t-g1", "gw-inspect")) {
            waitUntil(Duration.ofSeconds(5), robot::welcomed);
            assertThat(robot.received.get(0).getWelcome().getHeartbeatIntervalMs()).isEqualTo(200);
            waitUntil(Duration.ofSeconds(5), () -> view("G1").online());
            assertThat(view("G1").type()).isEqualTo("amr");
            assertThat(gateway.connected()).contains("G1");
            var registration = await(runtime.directory().get(ParticipantId.robot("G1"))).orElseThrow();
            assertThat(registration.can("gw-inspect")).isTrue();
            assertThat(registration.location()).isEqualTo("hall-1");

            robot.report(Json.object().put("battery", 80).put("x", 1.5));
            robot.report(Json.object().put("x", 2.5));
            waitUntil(Duration.ofSeconds(5), () -> view("G1").state() != null && view("G1").state().path("x").asDouble() == 2.5);
            assertThat(view("G1").state().path("battery").asInt()).isEqualTo(80);

            await(runtime.workflows().start("gw-inspect-flow", "gw-1", Json.object().put("rack", "R-7"), StartOptions.defaults()));
            waitUntil(Duration.ofSeconds(5), () -> !robot.commands(Command.Kind.ASSIGN).isEmpty());
            Command assign = robot.commands(Command.Kind.ASSIGN).get(0);
            assertThat(assign.getCapability()).isEqualTo("gw-inspect");
            assertThat(Json.parse(assign.getInputJson()).path("rack").asText()).isEqualTo("R-7");
            assertThat(assign.getIdempotencyKey()).isNotBlank();
            waitUntil(Duration.ofSeconds(5), () -> "SENT".equals(view("G1").taskStatus()));

            robot.update("u-1", assign.getTaskId(), TaskUpdate.Status.PROGRESS, Json.object().put("stage", "driving"));
            waitUntil(Duration.ofSeconds(5), () -> robot.acked("u-1"));
            assertThat(await(runtime.workflows().status("gw-1")).status()).isEqualTo(WorkflowStatus.Status.RUNNING);

            robot.update("u-2", assign.getTaskId(), TaskUpdate.Status.DONE, Json.object().put("temperature", 41));
            waitUntil(Duration.ofSeconds(5), () -> robot.acked("u-2"));
            // The acknowledgement follows the journal write, so the robot no longer holds the task.
            assertThat(view("G1").taskId()).isNull();
            WorkflowResult r = await(runtime.workflows().awaitResult("gw-1", Duration.ofSeconds(5)));
            assertThat(r.status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
            assertThat(r.result().path("by").asText()).isEqualTo("robot:G1");
            assertThat(r.result().path("data").path("temperature").asInt()).isEqualTo(41);

            // The same update again, as after a lost acknowledgement: acknowledged again, nothing changes.
            robot.update("u-3", assign.getTaskId(), TaskUpdate.Status.DONE, Json.object().put("temperature", 41));
            waitUntil(Duration.ofSeconds(5), () -> robot.acked("u-3"));
        }
    }

    @Test
    void aWrongTokenANoTokenAndAnUnknownFleetAreRefused() {
        try (TestRobot wrong = new TestRobot(channel, "G2", "amr", "not-the-token");
             TestRobot none = new TestRobot(channel, "G2", "amr", null);
             TestRobot unknownRobot = new TestRobot(channel, "nobody", "amr", "t-g2");
             TestRobot unknownFleet = new TestRobot(channel, "G2", "no-such-fleet", "t-g2")) {
            waitUntil(Duration.ofSeconds(5), () -> wrong.closedWith != null && none.closedWith != null
                    && unknownRobot.closedWith != null && unknownFleet.closedWith != null);
            assertThat(wrong.closedWith.getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
            assertThat(none.closedWith.getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
            assertThat(unknownRobot.closedWith.getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
            assertThat(unknownFleet.closedWith.getCode()).isEqualTo(Status.Code.NOT_FOUND);
            assertThat(wrong.welcomed()).isFalse();
            assertThat(await(runtime.directory().get(ParticipantId.robot("G2")))).isEmpty();
        }
    }

    @Test
    void aCommandTheRobotDoesNotAcknowledgeIsSentAgainWithTheSameKey() {
        try (TestRobot robot = new TestRobot(channel, "G3", "amr", "t-g3", "gw-retry")) {
            robot.ackCommands = false;
            waitUntil(Duration.ofSeconds(5), () -> view("G3").online());
            await(runtime.workflows().start("gw-retry-flow", "gw-retry-1", Json.object().put("rack", "R-1"), StartOptions.defaults()));
            waitUntil(Duration.ofSeconds(5), () -> robot.commands(Command.Kind.ASSIGN).size() >= 2);
            assertThat(view("G3").taskStatus()).isEqualTo("QUEUED");
            List<Command> sent = robot.commands(Command.Kind.ASSIGN);
            assertThat(sent).extracting(Command::getIdempotencyKey).containsOnly(sent.get(0).getIdempotencyKey());

            robot.ackCommands = true;
            waitUntil(Duration.ofSeconds(5), () -> "SENT".equals(view("G3").taskStatus()));
            int count = robot.commands(Command.Kind.ASSIGN).size();
            sleep(500);
            assertThat(robot.commands(Command.Kind.ASSIGN)).hasSize(count);
            robot.update("u-1", sent.get(0).getTaskId(), TaskUpdate.Status.DONE, null);
            assertThat(await(runtime.workflows().awaitResult("gw-retry-1", Duration.ofSeconds(5))).status())
                    .isEqualTo(WorkflowStatus.Status.COMPLETED);
        }
    }

    @Test
    void aRobotThatStopsSendingHeartbeatsGoesOfflineAndComesBackWithTheNext() {
        try (TestRobot robot = new TestRobot(channel, "G4", "amr", "t-g4", "gw-none")) {
            waitUntil(Duration.ofSeconds(5), () -> view("G4").online());
            sleep(1500);
            // Heartbeats for more than twice the 600 ms silence limit: still online.
            assertThat(view("G4").online()).isTrue();
            robot.heartbeats = false;
            waitUntil(Duration.ofSeconds(3), () -> !view("G4").online());
            assertThat(runtime.directory().presence(ParticipantId.robot("G4")).state().name()).isEqualTo("OFFLINE");
            robot.heartbeats = true;
            waitUntil(Duration.ofSeconds(3), () -> view("G4").online());
        }
    }

    @Test
    void aClosedStreamTakesTheRobotOfflineAndASecondConnectionReplacesTheFirst() {
        TestRobot first = new TestRobot(channel, "G5", "amr", "t-g5", "gw-none");
        waitUntil(Duration.ofSeconds(5), () -> view("G5").online());
        try (TestRobot second = new TestRobot(channel, "G5", "amr", "t-g5", "gw-none")) {
            waitUntil(Duration.ofSeconds(5), () -> first.closedWith != null);
            assertThat(first.closedWith.getCode()).isEqualTo(Status.Code.ABORTED);
            waitUntil(Duration.ofSeconds(5), second::welcomed);
            sleep(300);
            assertThat(view("G5").online()).isTrue();
            assertThat(gateway.connected()).contains("G5");
        }
        first.close();
        waitUntil(Duration.ofSeconds(5), () -> !view("G5").online());
        assertThat(gateway.connected()).doesNotContain("G5");
    }

    @Test
    void aRetiredRobotIsRefusedUntilItIsEnrolledAgain() {
        try (TestRobot robot = new TestRobot(channel, "G6", "amr", "t-g6", "gw-none")) {
            waitUntil(Duration.ofSeconds(5), () -> view("G6").online());
        }
        await(runtime.robots().retire("G6"));
        try (TestRobot again = new TestRobot(channel, "G6", "amr", "t-g6", "gw-none")) {
            waitUntil(Duration.ofSeconds(5), () -> again.closedWith != null);
            assertThat(again.closedWith.getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        }
        await(runtime.robots().enrol("amr", new com.provenmap.kin.robot.RobotInfo("G6", List.of(), null)));
        try (TestRobot back = new TestRobot(channel, "G6", "amr", "t-g6", "gw-none")) {
            waitUntil(Duration.ofSeconds(5), back::welcomed);
        }
    }
}
