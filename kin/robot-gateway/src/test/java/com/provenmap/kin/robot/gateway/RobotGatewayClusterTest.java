package com.provenmap.kin.robot.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.Kin;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.robot.FleetConnector;
import com.provenmap.kin.robot.RobotCommand;
import com.provenmap.kin.robot.RobotType;
import com.provenmap.kin.robot.gateway.GatewayTestSupport.TestRobot;
import com.provenmap.kin.robot.gateway.v1.Command;
import com.provenmap.kin.robot.gateway.v1.TaskUpdate;
import com.provenmap.kin.workflow.StartOptions;
import com.provenmap.kin.workflow.WorkflowResult;
import com.provenmap.kin.workflow.WorkflowStatus;
import io.grpc.ManagedChannel;
import io.grpc.Server;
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
import java.util.concurrent.TimeUnit;

import static com.provenmap.kin.robot.gateway.GatewayTestSupport.await;
import static com.provenmap.kin.robot.gateway.GatewayTestSupport.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Robot infrastructure phase 1: two nodes, each with a gateway. The robot's stream is on node B. Each node keeps
 * its own in-memory journal, which is enough here because no entity moves during the test.
 */
class RobotGatewayClusterTest {

    static ActorTestKit kitA, kitB;
    static Kin a, b;
    static RobotGateway gatewayA, gatewayB;
    static FleetConnector<JsonNode> connectorA;
    static Server serverB;
    static ManagedChannel channelB;

    static Kin node(ActorTestKit kit, RobotGateway gateway) {
        RobotType<JsonNode, JsonNode> amr = GatewayFleets.json("amr");
        Kin runtime = Kin.builder(kit.system())
                .modelGateway(new ScriptedModelGateway(r -> ScriptedModelGateway.reply(r, "ok")))
                .fleet(amr, gateway.connector(amr))
                .start();
        gateway.attach(runtime);
        return runtime;
    }

    @BeforeAll
    static void start() throws Exception {
        kitA = ActorTestKit.create("gateway-cluster", GatewayTestSupport.config());
        kitB = ActorTestKit.create("gateway-cluster", GatewayTestSupport.config());
        Cluster clusterA = Cluster.get(kitA.system());
        Cluster clusterB = Cluster.get(kitB.system());
        clusterA.manager().tell(Join.create(clusterA.selfMember().address()));
        waitUntil(Duration.ofSeconds(10), () -> clusterA.selfMember().status() == MemberStatus.up());
        clusterB.manager().tell(Join.create(clusterA.selfMember().address()));
        waitUntil(Duration.ofSeconds(20), () -> clusterB.selfMember().status() == MemberStatus.up()
                && clusterA.state().getMembers().spliterator().getExactSizeIfKnown() != 1);
        gatewayA = RobotGateway.create(RobotAuthenticator.insecureAllowAll()).ackTimeout(Duration.ofMillis(500));
        gatewayB = RobotGateway.create(RobotAuthenticator.insecureAllowAll()).ackTimeout(Duration.ofMillis(500));
        a = node(kitA, gatewayA);
        b = node(kitB, gatewayB);
        connectorA = gatewayA.connector(GatewayFleets.json("amr"));
        String name = InProcessServerBuilder.generateName();
        serverB = InProcessServerBuilder.forName(name).addService(gatewayB.service()).build().start();
        channelB = InProcessChannelBuilder.forName(name).build();
    }

    @AfterAll
    static void stop() {
        channelB.shutdownNow();
        serverB.shutdownNow();
        kitB.shutdownTestKit();
        kitA.shutdownTestKit();
    }

    @Test
    void aCommandSentOnOneNodeReachesARobotConnectedToTheOther() {
        try (TestRobot robot = new TestRobot(channelB, "C1", "amr", null, "gwc-none")) {
            waitUntil(Duration.ofSeconds(10), robot::welcomed);
            assertThat(gatewayA.connected()).isEmpty();
            assertThat(gatewayB.connected()).contains("C1");
            RobotCommand command = new RobotCommand(RobotCommand.Kind.ASSIGN, "C1", "direct-1", "direct-1/a0", "gwc-none",
                    Json.object().put("rack", "R-9"));
            // The nodes learn of each other's subscription a moment after start; the robot's entity retries the same way.
            waitUntil(Duration.ofSeconds(15), () -> {
                try {
                    connectorA.send(command).toCompletableFuture().get(3, TimeUnit.SECONDS);
                    return true;
                } catch (Exception e) {
                    return false;
                }
            });
            Command got = robot.commands(Command.Kind.ASSIGN).get(0);
            assertThat(got.getIdempotencyKey()).isEqualTo("direct-1/a0");
            assertThat(Json.parse(got.getInputJson()).path("rack").asText()).isEqualTo("R-9");

            RobotCommand toNobody = new RobotCommand(RobotCommand.Kind.ASSIGN, "not-connected", "direct-2", "direct-2/a0", "gwc-none", null);
            assertThatThrownBy(() -> connectorA.send(toNobody).toCompletableFuture().get(5, TimeUnit.SECONDS))
                    .hasMessageContaining("not connected to any node");
        }
    }

    @Test
    void aWorkflowStartedOnOneNodeIsFinishedByARobotConnectedToTheOther() {
        assertThat(await(a.workflows().publish(Json.parse("""
                {"schemaVersion":"1","id":"gwc-flow","start":"work","nodes":[
                  {"id":"work","type":"task","assignTo":{"capability":"gwc-scan","kinds":["robot"]},
                   "retry":{"maxAttempts":5,"backoff":"PT0.3S"},"next":"done"},
                  {"id":"done","type":"end","result":"state.work"}]}"""), "test")).published()).isTrue();
        try (TestRobot robot = new TestRobot(channelB, "C2", "amr", null, "gwc-scan")) {
            waitUntil(Duration.ofSeconds(10), () -> await(a.robots().view("C2")).online());
            await(a.workflows().start("gwc-flow", "gwc-1", Json.object(), StartOptions.defaults()));
            waitUntil(Duration.ofSeconds(15), () -> !robot.commands(Command.Kind.ASSIGN).isEmpty());
            robot.update("u-1", robot.commands(Command.Kind.ASSIGN).get(0).getTaskId(), TaskUpdate.Status.DONE,
                    Json.object().put("temperature", 38));
            WorkflowResult r = await(a.workflows().awaitResult("gwc-1", Duration.ofSeconds(10)));
            assertThat(r.status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
            assertThat(r.result().path("by").asText()).isEqualTo("robot:C2");
            assertThat(r.result().path("data").path("temperature").asInt()).isEqualTo(38);
            assertThat(await(b.robots().view("C2")).taskId()).isNull();
        }
    }
}
