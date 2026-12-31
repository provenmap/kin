package com.provenmap.kin.robot.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.Kin;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.participant.Capability;
import com.provenmap.kin.participant.ParticipantId;
import com.provenmap.kin.robot.FleetConnector;
import com.provenmap.kin.robot.RobotCommand;
import com.provenmap.kin.robot.RobotInfo;
import com.provenmap.kin.robot.RobotType;
import com.provenmap.kin.robot.TaskUpdate;
import com.provenmap.kin.robot.gateway.internal.Routing;
import com.provenmap.kin.robot.gateway.v1.Command;
import com.provenmap.kin.robot.gateway.v1.Hello;
import com.provenmap.kin.robot.gateway.v1.RobotLinkGrpc;
import com.provenmap.kin.robot.gateway.v1.RobotMessage;
import com.provenmap.kin.robot.gateway.v1.ServerMessage;
import com.provenmap.kin.robot.gateway.v1.UpdateAck;
import com.provenmap.kin.robot.gateway.v1.Welcome;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.Props;
import org.apache.pekko.actor.typed.javadsl.AskPattern;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.pubsub.Topic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Lets robots connect to this node over gRPC ({@code RobotLink.Connect}) and reaches them as a
 * {@link FleetConnector}. Create one gateway per runtime, on every node:
 *
 * <pre>{@code
 * RobotGateway gateway = RobotGateway.create(RobotAuthenticator.tokens(tokens));
 * RobotType<JsonNode, JsonNode> amr = GatewayFleets.json("amr");
 * Kin kin = Kin.on(storage).fleet(amr, gateway.connector(amr)).start();
 * gateway.attach(kin);
 * ServerBuilder.forPort(7443).useTransportSecurity(cert, key).addService(gateway.service()).build().start();
 * }</pre>
 *
 * <p>A robot is enrolled when it first connects with a token the authenticator accepts. It can connect to any node:
 * a command from the node that runs the robot's entity reaches the node that holds its stream through cluster
 * pub/sub. A command counts as sent when the robot acknowledges it. A task update is acknowledged to the robot only
 * after the robot's entity has recorded it.
 *
 * <p>The gateway does not open a port or configure TLS; the application adds {@link #service()} to its own gRPC
 * server. Tokens travel in metadata, so serve it with transport security.
 */
public final class RobotGateway {

    private static final Logger log = LoggerFactory.getLogger(RobotGateway.class);
    private static final Context.Key<String> TOKEN = Context.key("kin-robot-token");
    private static final Metadata.Key<String> AUTHORIZATION = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private final RobotAuthenticator authenticator;
    private volatile Duration heartbeatInterval = Duration.ofSeconds(5);
    private volatile Duration ackTimeout = Duration.ofSeconds(5);
    private final Map<String, Link<?>> links = new ConcurrentHashMap<>();
    private final Map<String, Connection> connections = new ConcurrentHashMap<>();
    private volatile Kin kin;
    private volatile ActorRef<Topic.Command<Routing.Routed>> topic;

    private RobotGateway(RobotAuthenticator authenticator) {
        this.authenticator = java.util.Objects.requireNonNull(authenticator, "authenticator");
    }

    public static RobotGateway create(RobotAuthenticator authenticator) {
        return new RobotGateway(authenticator);
    }

    /**
     * How often a robot with nothing else to send must send a heartbeat; 5 seconds unless set. A robot that sends
     * nothing for three intervals counts as offline. Set before {@code Kin} starts.
     */
    public RobotGateway heartbeatInterval(Duration interval) {
        if (interval == null || interval.isZero() || interval.isNegative()) throw new IllegalArgumentException("A positive interval is required");
        this.heartbeatInterval = interval;
        return this;
    }

    /** How long a command waits for the robot's acknowledgement before the send counts as failed; 5 seconds unless set. */
    public RobotGateway ackTimeout(Duration timeout) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) throw new IllegalArgumentException("A positive timeout is required");
        this.ackTimeout = timeout;
        return this;
    }

    /**
     * The connector for one robot type, to pass to {@code fleet(type, connector)} on the builder. Robots name the
     * type in {@code Hello.fleet}. It lists no robots: they enrol when they connect.
     */
    @SuppressWarnings("unchecked")
    public <R> FleetConnector<R> connector(RobotType<?, R> type) {
        return (FleetConnector<R>) links.computeIfAbsent(type.name(), n -> new Link<>(type));
    }

    /** Connects the gateway to a started runtime. Robots that connect before this are told the server is unavailable. */
    public RobotGateway attach(Kin runtime) {
        ActorSystem<?> system = runtime.system();
        ActorRef<Topic.Command<Routing.Routed>> t = system.systemActorOf(Topic.create(Routing.Routed.class, "kin-robot-gateway"),
                "kin-robot-gateway-topic", Props.empty());
        ActorRef<Routing.Routed> router = system.systemActorOf(router(), "kin-robot-gateway-router", Props.empty());
        t.tell(Topic.subscribe(router));
        this.topic = t;
        this.kin = runtime;
        return this;
    }

    /** The gRPC service to add to the application's server. */
    public ServerServiceDefinition service() {
        return ServerInterceptors.intercept(new LinkService(), new ServerInterceptor() {
            @Override
            public <Q, A> ServerCall.Listener<Q> interceptCall(ServerCall<Q, A> call, Metadata headers, ServerCallHandler<Q, A> next) {
                String header = headers.get(AUTHORIZATION);
                String token = header == null ? null : header.regionMatches(true, 0, "Bearer ", 0, 7) ? header.substring(7).trim() : header.trim();
                Context ctx = token == null ? Context.current() : Context.current().withValue(TOKEN, token);
                return Contexts.interceptCall(ctx, call, headers, next);
            }
        });
    }

    /** The robots whose stream this node holds now. */
    public Set<String> connected() {
        return new TreeSet<>(connections.keySet());
    }

    /** Ends every robot's stream on this node. The robots reconnect, to this node or another. */
    public void close() {
        for (Connection c : List.copyOf(connections.values())) c.end(Status.UNAVAILABLE.withDescription("The gateway is closing"));
    }

    // ---- sending ----

    private CompletionStage<Void> send(RobotCommand command) {
        Connection local = connections.get(command.robotId());
        if (local != null) return local.deliver(command);
        Kin runtime = kin;
        ActorRef<Topic.Command<Routing.Routed>> t = topic;
        if (runtime == null || t == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Robot " + command.robotId() + " is not connected"));
        }
        // Another node may hold the stream. Only that node answers; no answer means no node holds it.
        return AskPattern.<Topic.Command<Routing.Routed>, Routing.Delivered>ask(t,
                        replyTo -> Topic.publish(new Routing.Routed(command, replyTo)),
                        ackTimeout.plus(Duration.ofSeconds(1)), runtime.system().scheduler())
                .handle((delivered, err) -> {
                    if (err != null) {
                        throw new IllegalStateException("Robot " + command.robotId() + " is not connected to any node, or did not acknowledge");
                    }
                    return null;
                });
    }

    private Behavior<Routing.Routed> router() {
        return Behaviors.receiveMessage(routed -> {
            Connection local = connections.get(routed.command().robotId());
            if (local != null) {
                local.deliver(routed.command()).whenComplete((ok, err) -> {
                    if (err == null) routed.replyTo().tell(new Routing.Delivered(routed.command().idempotencyKey()));
                });
            }
            return Behaviors.same();
        });
    }

    /** One robot type's side of the gateway. */
    private final class Link<R> implements FleetConnector<R> {
        final RobotType<?, R> type;
        volatile Listener<R> listener;

        Link(RobotType<?, R> type) {
            this.type = type;
        }

        @Override
        public List<RobotInfo> robots() {
            return List.of();
        }

        @Override
        public CompletionStage<Void> send(RobotCommand command) {
            return RobotGateway.this.send(command);
        }

        @Override
        public void subscribe(Listener<R> l) {
            this.listener = l;
        }

        @Override
        public Duration silenceLimit() {
            return heartbeatInterval.multipliedBy(3);
        }

        void report(String robotId, JsonNode json) {
            Listener<R> l = listener;
            if (l != null) l.onReport(robotId, Json.convert(json, type.reportClass()));
        }
    }

    // ---- the stream ----

    private final class LinkService extends RobotLinkGrpc.RobotLinkImplBase {
        @Override
        public StreamObserver<RobotMessage> connect(StreamObserver<ServerMessage> out) {
            return new Connection(out, TOKEN.get());
        }
    }

    private final class Connection implements StreamObserver<RobotMessage> {
        private final StreamObserver<ServerMessage> out;
        private final String token;
        private final Map<String, CompletableFuture<Void>> awaitingAck = new ConcurrentHashMap<>();
        private volatile String robotId;
        private volatile Link<?> link;
        private volatile boolean greeted;
        private volatile boolean ready;
        private boolean ended;

        Connection(StreamObserver<ServerMessage> out, String token) {
            this.out = out;
            this.token = token;
        }

        @Override
        public void onNext(RobotMessage m) {
            try {
                if (!greeted) {
                    if (m.getBodyCase() != RobotMessage.BodyCase.HELLO) {
                        end(Status.INVALID_ARGUMENT.withDescription("The first message must be Hello"));
                        return;
                    }
                    greeted = true;
                    hello(m.getHello());
                    return;
                }
                if (!ready) return;
                FleetConnector.Listener<?> l = link.listener;
                switch (m.getBodyCase()) {
                    case REPORT -> {
                        JsonNode json;
                        try {
                            json = Json.parse(m.getReport().getReportJson());
                        } catch (RuntimeException e) {
                            log.debug("Robot {}: a report was not JSON", robotId);
                            return;
                        }
                        link.report(robotId, json);
                    }
                    case TASK_UPDATE -> taskUpdate(m.getTaskUpdate(), l);
                    case COMMAND_ACK -> {
                        CompletableFuture<Void> f = awaitingAck.remove(m.getCommandAck().getIdempotencyKey());
                        if (f != null) f.complete(null);
                    }
                    case HEARTBEAT -> l.onHeartbeat(robotId);
                    default -> { }
                }
            } catch (RuntimeException e) {
                log.warn("Robot {}: could not handle a message: {}", robotId, e.toString());
            }
        }

        private void hello(Hello h) {
            String id = h.getRobotId();
            Link<?> fleet = links.get(h.getFleet());
            Kin runtime = kin;
            if (id.isBlank()) {
                end(Status.INVALID_ARGUMENT.withDescription("Hello.robot_id is required"));
            } else if (!allowed(id, h.getFleet())) {
                // Answered before the fleet check, so a caller without a token learns nothing about fleet names.
                end(Status.UNAUTHENTICATED.withDescription("The token was refused"));
            } else if (fleet == null) {
                end(Status.NOT_FOUND.withDescription("No fleet named '" + h.getFleet() + "' on this server"));
            } else if (runtime == null || fleet.listener == null) {
                end(Status.UNAVAILABLE.withDescription("The runtime has not started"));
            } else {
                List<Capability> capabilities = new ArrayList<>();
                for (String c : h.getCapabilitiesList()) capabilities.add(Capability.of(c));
                RobotInfo info = new RobotInfo(id, capabilities, h.getLocation().isBlank() ? null : h.getLocation());
                runtime.directory().get(ParticipantId.robot(id))
                        .thenCompose(existing -> {
                            if (existing.isPresent() && !existing.get().active()) {
                                throw Status.PERMISSION_DENIED.withDescription("Robot " + id + " is retired").asRuntimeException();
                            }
                            return runtime.robots().enrol(fleet.type.name(), info);
                        })
                        .whenComplete((ok, err) -> {
                            if (err != null) {
                                Status s = Status.fromThrowable(err);
                                end(s.getCode() == Status.Code.PERMISSION_DENIED ? s
                                        : Status.UNAVAILABLE.withDescription("Could not enrol the robot; connect again"));
                                return;
                            }
                            welcome(id, fleet, List.copyOf(h.getHeldTaskIdsList()), h.getPaused());
                        });
            }
        }

        /** An authenticator that throws refuses the robot. */
        private boolean allowed(String id, String fleet) {
            try {
                return authenticator.allows(id, fleet, token);
            } catch (RuntimeException e) {
                log.warn("Robot {}: the authenticator failed: {}", id, e.toString());
                return false;
            }
        }

        private void welcome(String id, Link<?> fleet, List<String> held, boolean paused) {
            this.robotId = id;
            this.link = fleet;
            Connection old = connections.put(id, this);
            if (old != null && old != this) old.end(Status.ABORTED.withDescription("The robot connected again"));
            if (!write(ServerMessage.newBuilder().setWelcome(Welcome.newBuilder()
                    .setHeartbeatIntervalMs(heartbeatInterval.toMillis())).build())) {
                gone();
                return;
            }
            ready = true;
            log.info("Robot {} of fleet {} connected", id, fleet.type.name());
            fleet.listener.onConnected(id, held, paused);
        }

        private void taskUpdate(com.provenmap.kin.robot.gateway.v1.TaskUpdate u, FleetConnector.Listener<?> l) {
            TaskUpdate.Status status = switch (u.getStatus()) {
                case PROGRESS -> TaskUpdate.Status.PROGRESS;
                case DONE -> TaskUpdate.Status.DONE;
                case FAILED -> TaskUpdate.Status.FAILED;
                case FAULT -> TaskUpdate.Status.FAULT;
                case MILESTONE -> TaskUpdate.Status.MILESTONE;
                default -> null;
            };
            if (status == null || u.getTaskId().isBlank()) return;
            JsonNode detail = null;
            if (!u.getDetailJson().isBlank()) {
                try {
                    detail = Json.parse(u.getDetailJson());
                } catch (RuntimeException e) {
                    detail = Json.text(u.getDetailJson());
                }
            }
            // Acknowledged only once recorded. With no acknowledgement the robot sends the update again.
            l.onTaskUpdate(robotId, new TaskUpdate(u.getTaskId(), status, detail, u.getUpdateId().isBlank() ? null : u.getUpdateId())).whenComplete((ok, err) -> {
                if (err == null) write(ServerMessage.newBuilder().setUpdateAck(UpdateAck.newBuilder().setUpdateId(u.getUpdateId())).build());
                else log.info("Robot {}: update for task {} not recorded yet: {}", robotId, u.getTaskId(), err.toString());
            });
        }

        CompletionStage<Void> deliver(RobotCommand c) {
            CompletableFuture<Void> ack = awaitingAck.computeIfAbsent(c.idempotencyKey(), k -> new CompletableFuture<>());
            Command.Builder b = Command.newBuilder().setTaskId(c.taskId() == null ? "" : c.taskId())
                    .setIdempotencyKey(c.idempotencyKey()).setCapability(c.capability() == null ? "" : c.capability())
                    .setKind(switch (c.kind()) {
                        case ASSIGN -> Command.Kind.ASSIGN;
                        case CANCEL -> Command.Kind.CANCEL;
                        case PAUSE -> Command.Kind.PAUSE;
                        case RESUME -> Command.Kind.RESUME;
                    });
            JsonNode input = Json.orNull(c.input());
            if (input != null) b.setInputJson(Json.write(input));
            if (!write(ServerMessage.newBuilder().setCommand(b).build())) {
                awaitingAck.remove(c.idempotencyKey(), ack);
                return CompletableFuture.failedFuture(new IllegalStateException("The stream to robot " + c.robotId() + " is closed"));
            }
            return ack.orTimeout(ackTimeout.toMillis(), TimeUnit.MILLISECONDS)
                    .whenComplete((ok, err) -> awaitingAck.remove(c.idempotencyKey(), ack));
        }

        private synchronized boolean write(ServerMessage m) {
            if (ended) return false;
            try {
                out.onNext(m);
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }

        void end(Status status) {
            synchronized (this) {
                if (ended) return;
                ended = true;
                try {
                    out.onError(status.asRuntimeException());
                } catch (RuntimeException ignored) {
                    // The robot already went away.
                }
            }
            gone();
        }

        @Override
        public void onError(Throwable t) {
            synchronized (this) {
                ended = true;
            }
            gone();
        }

        @Override
        public void onCompleted() {
            synchronized (this) {
                if (!ended) {
                    ended = true;
                    try {
                        out.onCompleted();
                    } catch (RuntimeException ignored) {
                        // Already closed.
                    }
                }
            }
            gone();
        }

        /** The stream is over. Reports offline only if no newer stream of the same robot took its place. */
        private void gone() {
            ready = false;
            for (CompletableFuture<Void> f : List.copyOf(awaitingAck.values())) {
                f.completeExceptionally(new IllegalStateException("The stream to robot " + robotId + " closed"));
            }
            String id = robotId;
            Link<?> l = link;
            if (id != null && connections.remove(id, this) && l != null && l.listener != null) {
                log.info("Robot {} disconnected", id);
                l.listener.onConnection(id, false);
            }
        }
    }
}
