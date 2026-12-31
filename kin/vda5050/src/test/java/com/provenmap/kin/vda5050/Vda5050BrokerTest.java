package com.provenmap.kin.vda5050;

import com.provenmap.kin.Kin;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.workflow.StartOptions;
import com.provenmap.kin.workflow.WorkflowResult;
import com.provenmap.kin.workflow.WorkflowStatus;
import io.moquette.broker.Server;
import io.moquette.broker.config.MemoryConfig;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;

import static com.provenmap.kin.vda5050.Vda5050ConnectorTest.await;
import static com.provenmap.kin.vda5050.Vda5050ConnectorTest.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;

/** The same exchange over a real MQTT broker (Moquette, in this JVM) with {@link PahoMqttLink} on both sides. */
class Vda5050BrokerTest {

    @Test
    void anOrderAndItsStateCrossARealBroker() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        Path data = Files.createTempDirectory("kin-vda5050-broker");
        Properties p = new Properties();
        p.setProperty("host", "127.0.0.1");
        p.setProperty("port", String.valueOf(port));
        p.setProperty("allow_anonymous", "true");
        p.setProperty("persistence_enabled", "false");
        p.setProperty("data_path", data.toString());
        p.setProperty("websocket_port", "0");
        Server broker = new Server();
        broker.startServer(new MemoryConfig(p));
        ActorTestKit kit = Vda5050ConnectorTest.startKit();
        String uri = "tcp://127.0.0.1:" + port;
        try (PahoMqttLink kinSide = PahoMqttLink.connect(uri, "kin-test");
             PahoMqttLink agvSide = PahoMqttLink.connect(uri, "agv-test")) {
            Vda5050Connector connector = Vda5050Connector.builder(kinSide)
                    .agv(Vda5050.Agv.of("agv-b1", "acme", "b001", "vb-move"))
                    .acceptTimeout(Duration.ofSeconds(2)).build();
            Kin runtime = Kin.builder(kit.system())
                    .modelGateway(new ScriptedModelGateway(r -> ScriptedModelGateway.reply(r, "ok")))
                    .fleet(Vda5050.type("agv"), connector)
                    .start();
            Vda5050ConnectorTest.publishFlow(runtime, "vb-move");
            try (SimulatedAgv agv = new SimulatedAgv(agvSide, "acme", "b001", Duration.ofMillis(80))) {
                waitUntil(() -> await(runtime.robots().view("agv-b1")).online());
                await(runtime.workflows().start("vb-move-flow", "vb-move-1", Vda5050ConnectorTest.route("dock-2", "rack-3"),
                        StartOptions.defaults()));
                WorkflowResult r = await(runtime.workflows().awaitResult("vb-move-1", Duration.ofSeconds(15)));
                assertThat(r.status()).isEqualTo(WorkflowStatus.Status.COMPLETED);
                assertThat(r.result().path("by").asText()).isEqualTo("robot:agv-b1");
                assertThat(r.result().path("data").path("lastNodeId").asText()).isEqualTo("rack-3");
                assertThat(agv.ordersTaken()).hasSize(1);
            }
            // The AGV said OFFLINE on its connection topic when it stopped.
            waitUntil(() -> !await(runtime.robots().view("agv-b1")).online());
        } finally {
            kit.shutdownTestKit();
            broker.stopServer();
        }
    }
}
