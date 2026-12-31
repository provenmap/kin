package com.provenmap.kin.robot.testkit;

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
import io.grpc.Channel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * A robot for tests. It speaks the RobotLink protocol as a client library does: it says hello, sends heartbeats,
 * acknowledges commands, and sends each task update again until the server acknowledges it. The test scripts the
 * rest: a handler per capability, or updates sent by hand.
 *
 * <pre>{@code
 * try (InProcessGateway served = InProcessGateway.serve(gateway);
 *      TestRobot robot = TestRobot.named("amr-1").fleet("amr").capabilities("inspect-rack")
 *              .handle("inspect-rack", input -> Json.object().put("temperature", 41))
 *              .connect(served.channel())) {
 *     // start a workflow, then assert on its result
 * }
 * }</pre>
 *
 * <p>A handler runs once for one idempotency key. A command seen again is acknowledged and not run again.
 */
public final class TestRobot implements AutoCloseable {

    /** What a {@link TestRobot} is before it connects. */
    public static final class Setup {
        private final String id;
        private String fleet = "robots";
        private String token;
        private String location = "";
        private final List<String> capabilities = new ArrayList<>();
        private final List<String> held = new ArrayList<>();
        private boolean paused;
        private Duration resendEvery = Duration.ofMillis(200);
        private final Map<String, Function<JsonNode, JsonNode>> handlers = new ConcurrentHashMap<>();

        private Setup(String id) {
            this.id = id;
        }

        /** The robot type's name on the server. */
        public Setup fleet(String name) {
            this.fleet = name;
            return this;
        }

        public Setup token(String value) {
            this.token = value;
            return this;
        }

        public Setup location(String value) {
            this.location = value == null ? "" : value;
            return this;
        }

        public Setup capabilities(String... names) {
            capabilities.addAll(List.of(names));
            return this;
        }

        /** The task ids the robot says it holds when it connects, as after a restart with a task in hand. */
        public Setup holding(String... taskIds) {
            held.addAll(List.of(taskIds));
            return this;
        }

        /** Says in {@code Hello} that the robot is holding its work after a pause. */
        public Setup paused(boolean value) {
            this.paused = value;
            return this;
        }

        /** How often an unacknowledged task update is sent again; 200 ms unless set. */
        public Setup resendEvery(Duration interval) {
            this.resendEvery = interval;
            return this;
        }

        /**
         * Runs for each assigned task with this capability. Its return value is sent as {@code DONE}; an exception
         * is sent as {@code FAULT}. The capability is added to the robot's capabilities.
         */
        public Setup handle(String capability, Function<JsonNode, JsonNode> handler) {
            if (!capabilities.contains(capability)) capabilities.add(capability);
            handlers.put(capability, handler);
            return this;
        }

        public TestRobot connect(Channel channel) {
            return new TestRobot(this, channel);
        }
    }

    public static Setup named(String robotId) {
        return new Setup(robotId);
    }

    private final String id;
    private final Setup setup;
    private final List<ServerMessage> received = new CopyOnWriteArrayList<>();
    private final Map<String, RobotMessage> unacked = new ConcurrentHashMap<>();
    private final Set<String> seenKeys = ConcurrentHashMap.newKeySet();
    private final AtomicLong updateSeq = new AtomicLong();
    private final StreamObserver<RobotMessage> out;
    private final ScheduledExecutorService timer;
    private volatile Status closedWith;
    private volatile boolean ackCommands = true;
    private volatile boolean heartbeats = true;
    private volatile boolean paused;
    private volatile long heartbeatMs = 50;

    private TestRobot(Setup setup, Channel channel) {
        this.id = setup.id;
        this.setup = setup;
        this.paused = setup.paused;
        this.timer = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "test-robot-" + id);
            t.setDaemon(true);
            return t;
        });
        Metadata md = new Metadata();
        if (setup.token != null) md.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer " + setup.token);
        out = RobotLinkGrpc.newStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(md))
                .connect(new StreamObserver<>() {
                    @Override
                    public void onNext(ServerMessage m) {
                        received.add(m);
                        if (m.hasWelcome() && m.getWelcome().getHeartbeatIntervalMs() > 0) {
                            heartbeatMs = Math.max(10, m.getWelcome().getHeartbeatIntervalMs() / 2);
                        }
                        if (m.hasUpdateAck()) unacked.remove(m.getUpdateAck().getUpdateId());
                        if (m.hasCommand()) onCommand(m.getCommand());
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
        send(RobotMessage.newBuilder().setHello(Hello.newBuilder().setRobotId(id).setFleet(setup.fleet)
                .addAllCapabilities(setup.capabilities).setLocation(setup.location).setClient("kin-robot-testkit")
                .addAllHeldTaskIds(setup.held).setPaused(setup.paused)).build());
        timer.schedule(this::beat, heartbeatMs, TimeUnit.MILLISECONDS);
        long resend = Math.max(10, setup.resendEvery.toMillis());
        timer.scheduleAtFixedRate(() -> {
            if (closedWith == null && welcomed()) for (RobotMessage m : unacked.values()) send(m);
        }, resend, resend, TimeUnit.MILLISECONDS);
    }

    private void beat() {
        if (heartbeats && closedWith == null && welcomed()) {
            send(RobotMessage.newBuilder().setHeartbeat(Heartbeat.getDefaultInstance()).build());
        }
        if (!timer.isShutdown()) timer.schedule(this::beat, heartbeatMs, TimeUnit.MILLISECONDS);
    }

    private void onCommand(Command c) {
        if (!ackCommands) return;
        acknowledge(c);
        if (c.getKind() == Command.Kind.PAUSE) paused = true;
        if (c.getKind() == Command.Kind.RESUME) paused = false;
        if (c.getKind() == Command.Kind.CANCEL) {
            // The server has closed the task: drop what is still waiting to be acknowledged for it.
            unacked.values().removeIf(m -> m.getTaskUpdate().getTaskId().equals(c.getTaskId()));
        }
        if (c.getKind() != Command.Kind.ASSIGN || !seenKeys.add(c.getIdempotencyKey())) return;
        Function<JsonNode, JsonNode> handler = setup.handlers.get(c.getCapability());
        if (handler == null) return;
        timer.execute(() -> {
            try {
                done(c.getTaskId(), handler.apply(c.getInputJson().isBlank() ? Json.object() : Json.parse(c.getInputJson())));
            } catch (RuntimeException e) {
                fault(c.getTaskId(), Json.object().put("error", String.valueOf(e.getMessage())));
            }
        });
    }

    private synchronized void send(RobotMessage m) {
        try {
            out.onNext(m);
        } catch (RuntimeException ignored) {
            // The stream is closed.
        }
    }

    // ---- what the test does ----

    public String id() {
        return id;
    }

    /** Stops or starts acknowledging commands, to play a robot that does not answer. Handlers do not run either. */
    public TestRobot ackCommands(boolean value) {
        this.ackCommands = value;
        return this;
    }

    /** Stops or starts heartbeats, to play a robot that went silent with its stream still open. */
    public TestRobot heartbeats(boolean value) {
        this.heartbeats = value;
        return this;
    }

    public void acknowledge(Command c) {
        send(RobotMessage.newBuilder().setCommandAck(CommandAck.newBuilder().setIdempotencyKey(c.getIdempotencyKey())).build());
    }

    /** Sends the robot's current state. Not acknowledged and not sent again. */
    public void report(JsonNode state) {
        send(RobotMessage.newBuilder().setReport(Report.newBuilder().setReportJson(Json.write(state))).build());
    }

    /** Each of these sends a task update and returns its update id; the update is sent again until acknowledged. */
    public String progress(String taskId, JsonNode detail) {
        return update(taskId, TaskUpdate.Status.PROGRESS, detail);
    }

    public String milestone(String taskId, JsonNode detail) {
        return update(taskId, TaskUpdate.Status.MILESTONE, detail);
    }

    public String done(String taskId, JsonNode result) {
        return update(taskId, TaskUpdate.Status.DONE, result);
    }

    public String failed(String taskId, JsonNode detail) {
        return update(taskId, TaskUpdate.Status.FAILED, detail);
    }

    public String fault(String taskId, JsonNode detail) {
        return update(taskId, TaskUpdate.Status.FAULT, detail);
    }

    private String update(String taskId, TaskUpdate.Status status, JsonNode detail) {
        String updateId = id + "-u" + updateSeq.incrementAndGet();
        TaskUpdate.Builder b = TaskUpdate.newBuilder().setUpdateId(updateId).setTaskId(taskId).setStatus(status);
        if (detail != null) b.setDetailJson(Json.write(detail));
        RobotMessage m = RobotMessage.newBuilder().setTaskUpdate(b).build();
        unacked.put(updateId, m);
        send(m);
        return updateId;
    }

    // ---- what the test reads ----

    public boolean welcomed() {
        return received.stream().anyMatch(ServerMessage::hasWelcome);
    }

    /** True after a {@code PAUSE} and until a {@code RESUME}. */
    public boolean paused() {
        return paused;
    }

    /** The status the server ended the stream with, or null while it is open. */
    public Status closedWith() {
        return closedWith;
    }

    /** Every command of this kind received so far, repeats included. */
    public List<Command> commands(Command.Kind kind) {
        return received.stream().filter(ServerMessage::hasCommand).map(ServerMessage::getCommand)
                .filter(c -> c.getKind() == kind).toList();
    }

    /** Whether the server has acknowledged this update, which it does only after recording it. */
    public boolean acknowledged(String updateId) {
        return received.stream().anyMatch(m -> m.hasUpdateAck() && m.getUpdateAck().getUpdateId().equals(updateId));
    }

    /** Waits for the server's {@code Welcome}. Fails if the stream ends first. */
    public TestRobot awaitWelcome(Duration max) {
        await(max, "no Welcome", () -> welcomed() || closedWith != null);
        if (!welcomed()) throw new AssertionError("Robot " + id + " was refused: " + closedWith);
        return this;
    }

    /** Waits for the first command of this kind and returns it. */
    public Command awaitCommand(Command.Kind kind, Duration max) {
        await(max, "no " + kind + " command", () -> !commands(kind).isEmpty());
        return commands(kind).get(0);
    }

    public void awaitAcknowledged(String updateId, Duration max) {
        await(max, "update " + updateId + " was not acknowledged", () -> acknowledged(updateId));
    }

    private void await(Duration max, String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + max.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
        throw new AssertionError("Robot " + id + ": " + what + " within " + max);
    }

    /** Ends the stream, as a robot that shuts down does. */
    @Override
    public synchronized void close() {
        timer.shutdownNow();
        try {
            out.onCompleted();
        } catch (RuntimeException ignored) {
            // Already closed.
        }
    }

    /** Breaks the stream without a goodbye, as a lost link does. */
    public synchronized void dropLink() {
        timer.shutdownNow();
        try {
            out.onError(Status.CANCELLED.withDescription("link dropped by the test").asRuntimeException());
        } catch (RuntimeException ignored) {
            // Already closed.
        }
    }
}
