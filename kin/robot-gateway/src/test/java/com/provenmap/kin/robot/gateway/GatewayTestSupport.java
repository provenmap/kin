package com.provenmap.kin.robot.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.robot.gateway.v1.Command;
import com.provenmap.kin.robot.gateway.v1.CommandAck;
import com.provenmap.kin.robot.gateway.v1.Heartbeat;
import com.provenmap.kin.robot.gateway.v1.Hello;
import com.provenmap.kin.robot.gateway.v1.Report;
import com.provenmap.kin.robot.gateway.v1.RobotLinkGrpc;
import com.provenmap.kin.robot.gateway.v1.RobotMessage;
import com.provenmap.kin.robot.gateway.v1.ServerMessage;
import com.provenmap.kin.robot.gateway.v1.TaskUpdate;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import org.apache.pekko.persistence.testkit.PersistenceTestKitPlugin;
import org.apache.pekko.persistence.testkit.PersistenceTestKitSnapshotPlugin;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** A cluster config with the in-memory journal, and a robot that speaks the RobotLink protocol, for tests. */
final class GatewayTestSupport {

    private GatewayTestSupport() {}

    static Config config() {
        return ConfigFactory.parseString("""
                pekko.actor.provider = cluster
                pekko.remote.artery.canonical.hostname = 127.0.0.1
                pekko.remote.artery.canonical.port = 0
                pekko.cluster.jmx.multi-mbeans-in-same-jvm = on
                pekko.cluster.sharding.entity-restart-backoff = 100ms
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
                """)
                .withFallback(PersistenceTestKitPlugin.getInstance().config())
                .withFallback(PersistenceTestKitSnapshotPlugin.config())
                .withFallback(ConfigFactory.load());
    }

    static <T> T await(CompletionStage<T> stage) {
        try {
            return stage.toCompletableFuture().get(15, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("Future did not complete: " + e, e);
        }
    }

    static void waitUntil(Duration max, BooleanSupplier condition) {
        long deadline = System.nanoTime() + max.toNanos();
        while (System.nanoTime() < deadline) {
            try {
                if (condition.getAsBoolean()) return;
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
        throw new AssertionError("Condition not met within " + max);
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** A robot on the other end of the stream. It does what a client library would: heartbeats and acknowledgements. */
    static final class TestRobot implements AutoCloseable {
        final String id;
        final List<ServerMessage> received = new CopyOnWriteArrayList<>();
        volatile Status closedWith;
        volatile boolean ackCommands = true;
        volatile boolean heartbeats = true;
        private final StreamObserver<RobotMessage> out;
        private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "test-robot");
            t.setDaemon(true);
            return t;
        });

        TestRobot(ManagedChannel channel, String id, String fleet, String token, String... capabilities) {
            this.id = id;
            Metadata md = new Metadata();
            if (token != null) md.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + token);
            out = RobotLinkGrpc.newStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(md))
                    .connect(new StreamObserver<>() {
                        @Override
                        public void onNext(ServerMessage m) {
                            received.add(m);
                            if (m.hasCommand() && ackCommands) ack(m.getCommand());
                        }

                        @Override
                        public void onError(Throwable t) {
                            closedWith = Status.fromThrowable(t);
                        }

                        @Override
                        public void onCompleted() {
                            closedWith = Status.OK;
                        }
                    });
            send(RobotMessage.newBuilder().setHello(Hello.newBuilder().setRobotId(id).setFleet(fleet)
                    .addAllCapabilities(List.of(capabilities)).setLocation("hall-1").setClient("test")).build());
            timer.scheduleAtFixedRate(() -> {
                if (heartbeats && closedWith == null && welcomed()) {
                    send(RobotMessage.newBuilder().setHeartbeat(Heartbeat.getDefaultInstance()).build());
                }
            }, 50, 50, TimeUnit.MILLISECONDS);
        }

        private synchronized void send(RobotMessage m) {
            try {
                out.onNext(m);
            } catch (RuntimeException ignored) {
                // The stream is closed.
            }
        }

        boolean welcomed() {
            return received.stream().anyMatch(ServerMessage::hasWelcome);
        }

        List<Command> commands(Command.Kind kind) {
            return received.stream().filter(ServerMessage::hasCommand).map(ServerMessage::getCommand)
                    .filter(c -> c.getKind() == kind).toList();
        }

        boolean acked(String updateId) {
            return received.stream().anyMatch(m -> m.hasUpdateAck() && m.getUpdateAck().getUpdateId().equals(updateId));
        }

        void ack(Command c) {
            send(RobotMessage.newBuilder().setCommandAck(CommandAck.newBuilder().setIdempotencyKey(c.getIdempotencyKey())).build());
        }

        void report(JsonNode json) {
            send(RobotMessage.newBuilder().setReport(Report.newBuilder().setReportJson(Json.write(json))).build());
        }

        void update(String updateId, String taskId, TaskUpdate.Status status, JsonNode detail) {
            TaskUpdate.Builder b = TaskUpdate.newBuilder().setUpdateId(updateId).setTaskId(taskId).setStatus(status);
            if (detail != null) b.setDetailJson(Json.write(detail));
            send(RobotMessage.newBuilder().setTaskUpdate(b).build());
        }

        @Override
        public synchronized void close() {
            timer.shutdownNow();
            try {
                out.onCompleted();
            } catch (RuntimeException ignored) {
                // Already closed.
            }
        }
    }
}
