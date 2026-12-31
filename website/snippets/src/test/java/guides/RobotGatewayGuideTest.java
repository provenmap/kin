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
import com.provenmap.kin.robot.gateway.v1.CommandAck;
import com.provenmap.kin.robot.gateway.v1.Hello;
import com.provenmap.kin.robot.gateway.v1.RobotLinkGrpc;
import com.provenmap.kin.robot.gateway.v1.RobotMessage;
import com.provenmap.kin.robot.gateway.v1.ServerMessage;
import com.provenmap.kin.robot.gateway.v1.TaskUpdate;
import com.provenmap.kin.workflow.StartOptions;
import com.provenmap.kin.workflow.WorkflowResult;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.TlsServerCredentials;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Snippets for the robot gateway section of the robots guide. */
class RobotGatewayGuideTest {

    // docs:start:serve
    static Server serve(RobotGateway gateway, File certChain, File privateKey) throws IOException {
        return Grpc.newServerBuilderForPort(7443, TlsServerCredentials.create(certChain, privateKey))
                .addService(gateway.service())
                .build()
                .start();
    }
    // docs:end:serve

    @Test
    void aRobotConnectsTakesATaskAndReportsItDone() throws Exception {
        ActorTestKit kit = TestRuntime.kit();
        Map<String, String> tokenByRobotId = Map.of("amr-12", "a-long-random-token");
        // docs:start:gateway
        RobotGateway gateway = RobotGateway.create(RobotAuthenticator.tokens(tokenByRobotId));
        RobotType<JsonNode, JsonNode> amr = GatewayFleets.json("amr",
                (state, capability) -> state.path("battery").asInt(100) >= 20);   // a battery floor
        Kin runtime = Kin.builder(kit.system())
                .singleNode()
                .modelGateway(new ScriptedModelGateway(r -> ScriptedModelGateway.reply(r, "ok")))
                .fleet(amr, gateway.connector(amr))
                .start();
        gateway.attach(runtime);
        // docs:end:gateway
        String name = InProcessServerBuilder.generateName();
        Server server = InProcessServerBuilder.forName(name).addService(gateway.service()).build().start();
        ManagedChannel channel = InProcessChannelBuilder.forName(name).build();
        try {
            assertThat(runtime.workflows().publish(Json.parse("""
                    {"schemaVersion":"1","id":"inspect","start":"scan","nodes":[
                      {"id":"scan","type":"task","assignTo":{"capability":"inspect-rack","kinds":["robot"]},
                       "input":"{'rack': input.rack}","timeout":"PT5M",
                       "retry":{"maxAttempts":3,"backoff":"PT1S"},"next":"done"},
                      {"id":"done","type":"end","result":"state.scan.data"}]}"""), "docs")
                    .toCompletableFuture().get(10, TimeUnit.SECONDS).published()).isTrue();

            // The robot's side, with the stub generated from robot_link.proto.
            Metadata token = new Metadata();
            token.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer a-long-random-token");
            AtomicReference<StreamObserver<RobotMessage>> toServer = new AtomicReference<>();
            toServer.set(RobotLinkGrpc.newStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(token))
                    .connect(new StreamObserver<>() {
                        @Override
                        public void onNext(ServerMessage m) {
                            if (m.hasWelcome()) {
                                runtime.workflows().start("inspect", "inspect-1", Json.object().put("rack", "R-7"), StartOptions.defaults());
                            } else if (m.hasCommand() && m.getCommand().getKind() == Command.Kind.ASSIGN) {
                                Command c = m.getCommand();
                                toServer.get().onNext(RobotMessage.newBuilder().setCommandAck(
                                        CommandAck.newBuilder().setIdempotencyKey(c.getIdempotencyKey())).build());
                                toServer.get().onNext(RobotMessage.newBuilder().setTaskUpdate(TaskUpdate.newBuilder()
                                        .setUpdateId("u-1").setTaskId(c.getTaskId()).setStatus(TaskUpdate.Status.DONE)
                                        .setDetailJson("{\"temperature\": 41}")).build());
                            }
                        }

                        @Override
                        public void onError(Throwable t) { }

                        @Override
                        public void onCompleted() { }
                    }));
            toServer.get().onNext(RobotMessage.newBuilder().setHello(Hello.newBuilder().setRobotId("amr-12").setFleet("amr")
                    .addCapabilities("inspect-rack").setLocation("hall-1")).build());

            WorkflowResult result = null;
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (result == null && System.nanoTime() < deadline) {
                try {
                    result = runtime.workflows().awaitResult("inspect-1", Duration.ofSeconds(2)).toCompletableFuture().get(5, TimeUnit.SECONDS);
                } catch (Exception notStartedYet) {
                    Thread.sleep(100);
                }
            }
            assertThat(result).isNotNull();
            assertThat(result.result().path("temperature").asInt()).isEqualTo(41);
        } finally {
            channel.shutdownNow();
            server.shutdownNow();
            kit.shutdownTestKit();
        }
    }
}
