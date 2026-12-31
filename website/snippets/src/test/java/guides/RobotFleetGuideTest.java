package guides;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.Kin;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.robot.RobotType;
import com.provenmap.kin.robot.gateway.GatewayFleets;
import com.provenmap.kin.robot.gateway.RobotAuthenticator;
import com.provenmap.kin.robot.gateway.RobotGateway;
import com.provenmap.kin.robot.gateway.v1.Command;
import com.provenmap.kin.robot.testkit.InProcessGateway;
import com.provenmap.kin.robot.testkit.TestRobot;
import com.provenmap.kin.vda5050.InMemoryMqtt;
import com.provenmap.kin.vda5050.MqttLink;
import com.provenmap.kin.vda5050.SimulatedAgv;
import com.provenmap.kin.vda5050.Vda5050;
import com.provenmap.kin.vda5050.Vda5050Connector;
import com.provenmap.kin.workflow.StartOptions;
import com.provenmap.kin.workflow.WorkflowResult;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Snippets for the robots guide: the test kit, milestones, waiting for a free robot, pause, and VDA 5050. */
class RobotFleetGuideTest {

    static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    static WorkflowResult result(Kin runtime, String instance) throws Exception {
        return await(runtime.workflows().awaitResult(instance, Duration.ofSeconds(15)));
    }

    @Test
    void aTestRobotTakesATaskReportsMilestonesAndIsPaused() throws Exception {
        ActorTestKit kit = TestRuntime.kit();
        RobotGateway gateway = RobotGateway.create(RobotAuthenticator.insecureAllowAll());
        RobotType<JsonNode, JsonNode> amr = GatewayFleets.json("amr");
        Kin runtime = Kin.builder(kit.system())
                .singleNode()
                .modelGateway(new ScriptedModelGateway(r -> ScriptedModelGateway.reply(r, "ok")))
                .fleet(amr, gateway.connector(amr))
                .start();
        gateway.attach(runtime);
        try {
            assertThat(await(runtime.workflows().publish(Json.parse(
                    // docs:start:wait
                    """
                    {"schemaVersion":"1","id":"inspect","start":"scan","nodes":[
                      {"id":"scan","type":"task","timeout":"PT5M",
                       "assignTo":{"capability":"inspect-rack","kinds":["robot"],"waitForFree":true},
                       "input":"{'rack': input.rack}",
                       "retry":{"maxAttempts":3,"backoff":"PT1S"},"next":"done"},
                      {"id":"done","type":"end","result":"state.scan"}]}"""
                    // docs:end:wait
            ), "docs")).published()).isTrue();

            // docs:start:testkit
            try (InProcessGateway served = InProcessGateway.serve(gateway);
                 TestRobot robot = TestRobot.named("amr-12").fleet("amr")
                         .handle("inspect-rack", input -> Json.object().put("rack", input.path("rack").asText()).put("temperature", 41))
                         .connect(served.channel())
                         .awaitWelcome(Duration.ofSeconds(10))) {
                runtime.workflows().start("inspect", "inspect-1", Json.object().put("rack", "R-7"), StartOptions.defaults());
                WorkflowResult done = result(runtime, "inspect-1");
                assertThat(done.result().path("by").asText()).isEqualTo("robot:amr-12");
                assertThat(done.result().path("data").path("temperature").asInt()).isEqualTo(41);
            }
            // docs:end:testkit

            try (InProcessGateway served = InProcessGateway.serve(gateway);
                 TestRobot robot = TestRobot.named("amr-13").fleet("amr").capabilities("inspect-rack")
                         .connect(served.channel()).awaitWelcome(Duration.ofSeconds(10))) {
                // docs:start:pause
                await(runtime.robots().pause("amr-13"));    // PAUSE goes to the robot; it gets no new task
                // docs:end:pause
                robot.awaitCommand(Command.Kind.PAUSE, Duration.ofSeconds(10));
                runtime.workflows().start("inspect", "inspect-2", Json.object().put("rack", "R-8"), StartOptions.defaults());
                Thread.sleep(500);
                assertThat(robot.commands(Command.Kind.ASSIGN)).isEmpty();
                // docs:start:resume
                await(runtime.robots().resume("amr-13"));   // RESUME goes to the robot; the waiting task follows
                // docs:end:resume

                // docs:start:scripted
                String taskId = robot.awaitCommand(Command.Kind.ASSIGN, Duration.ofSeconds(10)).getTaskId();
                robot.milestone(taskId, Json.object().put("stage", "at-rack"));
                robot.done(taskId, Json.object().put("temperature", 39));
                WorkflowResult scripted = result(runtime, "inspect-2");
                assertThat(scripted.result().path("milestones").get(0).path("detail").path("stage").asText()).isEqualTo("at-rack");
                // docs:end:scripted
            }
        } finally {
            kit.shutdownTestKit();
        }
    }

    @Test
    void aSimulatedAgvTakesAVda5050Order() throws Exception {
        ActorTestKit kit = TestRuntime.kit();
        try (InMemoryMqtt broker = new InMemoryMqtt()) {
            MqttLink mqtt = broker.link();   // in production: PahoMqttLink.connect("ssl://broker.example.com:8883", "kin-1", options)
            // docs:start:vda5050
            Vda5050Connector agvs = Vda5050Connector.builder(mqtt)
                    .agv(Vda5050.Agv.of("agv-7", "acme", "0007", "move-pallet"))
                    .build();
            Kin runtime = Kin.builder(kit.system())
                    .singleNode()
                    .modelGateway(new ScriptedModelGateway(r -> ScriptedModelGateway.reply(r, "ok")))
                    .fleet(Vda5050.type("agv"), agvs)
                    .start();
            // docs:end:vda5050
            assertThat(await(runtime.workflows().publish(Json.parse("""
                    {"schemaVersion":"1","id":"move","start":"drive","nodes":[
                      {"id":"drive","type":"task","timeout":"PT5M",
                       "assignTo":{"capability":"move-pallet","kinds":["robot"],"waitForFree":true},
                       "input":"input","retry":{"maxAttempts":3,"backoff":"PT1S"},"next":"done"},
                      {"id":"done","type":"end","result":"state.drive"}]}"""), "docs")).published()).isTrue();
            // docs:start:agv
            try (SimulatedAgv agv = new SimulatedAgv(broker.link(), "acme", "0007", Duration.ofMillis(50))) {
                JsonNode input = Json.parse("""
                        {"nodes": [{"nodeId": "dock-1"},
                                   {"nodeId": "rack-7", "actions": [
                                       {"actionId": "drop-1", "actionType": "drop", "blockingType": "HARD"}]}]}""");
                runtime.workflows().start("move", "move-1", input, StartOptions.defaults());
                WorkflowResult moved = result(runtime, "move-1");
                assertThat(moved.result().path("by").asText()).isEqualTo("robot:agv-7");
                assertThat(moved.result().path("data").path("lastNodeId").asText()).isEqualTo("rack-7");
            }
            // docs:end:agv
        } finally {
            kit.shutdownTestKit();
        }
    }
}
