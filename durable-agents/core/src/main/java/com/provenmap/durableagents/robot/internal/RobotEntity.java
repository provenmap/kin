package com.provenmap.durableagents.robot.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.internal.JsonSerializable;
import com.provenmap.durableagents.internal.Services;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.participant.ParticipantId;
import com.provenmap.durableagents.participant.Presence;
import com.provenmap.durableagents.robot.RobotCommand;
import com.provenmap.durableagents.robot.RobotType;
import com.provenmap.durableagents.robot.RobotView;
import com.provenmap.durableagents.robot.TaskUpdate;
import com.provenmap.durableagents.workflow.internal.WorkflowCommand;
import com.provenmap.durableagents.workflow.internal.WorkflowEntity;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.SupervisorStrategy;
import org.apache.pekko.actor.typed.javadsl.ActorContext;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.javadsl.TimerScheduler;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityTypeKey;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.persistence.typed.RecoveryCompleted;
import org.apache.pekko.persistence.typed.javadsl.CommandHandler;
import org.apache.pekko.persistence.typed.javadsl.Effect;
import org.apache.pekko.persistence.typed.javadsl.EventHandler;
import org.apache.pekko.persistence.typed.javadsl.EventSourcedBehavior;
import org.apache.pekko.persistence.typed.javadsl.SignalHandler;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * One robot, sharded by robot id. The journal records what the robot was asked to do and what it confirmed:
 * task accepted, sent, done, failed, cancelled, and going online or offline. Reports update the robot's current
 * state in memory only; the state is saved in the snapshot taken with each journaled event, and shown as stale
 * after a restart until the next report.
 */
public final class RobotEntity extends EventSourcedBehavior<RobotEntity.Command, RobotEntity.Event, RobotEntity.State> {

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "durable-agents-robot");

    public sealed interface Command extends JsonSerializable {}

    public record Report(JsonNode report) implements Command {}

    public record Connection(boolean online) implements Command {}

    public record AssignTask(String taskId, String instanceId, String stepKey, int attempt, String capability,
                             JsonNode input) implements Command {}

    public record CancelTask(String taskId) implements Command {}

    public record Expire(String taskId) implements Command {}

    public record Sent(String taskId, Throwable error) implements Command {}

    public record Get(ActorRef<RobotView> replyTo) implements Command {}

    public record SimulateCrash() implements Command {}

    public sealed interface Event extends JsonSerializable {}

    public record TaskAccepted(Job job, Instant at) implements Event {}

    public record TaskSent(String taskId, Instant at) implements Event {}

    public record TaskDone(String taskId, JsonNode result, Instant at) implements Event {}

    public record TaskFailed(String taskId, String reason, boolean fault, Instant at) implements Event {}

    public record TaskCancelled(String taskId, Instant at) implements Event {}

    public record WentOnline(Instant at) implements Event {}

    public record WentOffline(Instant at) implements Event {}

    /** The task a robot holds. {@code queuedUntil} is when an unsent command expires. */
    public record Job(String taskId, String instanceId, String stepKey, int attempt, String capability, JsonNode input,
                      boolean sent, Instant queuedUntil) implements JsonSerializable {
        Job markSent() {
            return new Job(taskId, instanceId, stepKey, attempt, capability, input, true, queuedUntil);
        }

        String key() {
            return taskId + "/a" + attempt;
        }
    }

    /**
     * @param telemetry the robot's state from its last report, as saved in the latest snapshot
     * @param finished  recent tasks already done, failed or cancelled; their late updates are ignored, and a repeated
     *                  assignment gets the recorded outcome again
     */
    public record State(JsonNode telemetry, Instant telemetryAt, boolean online, Job job, List<Outcome> finished)
            implements JsonSerializable {
        public State {
            telemetry = Json.orNull(telemetry);
            finished = finished == null ? List.of() : List.copyOf(finished);
        }

        State with(Job j) {
            return new State(telemetry, telemetryAt, online, j, finished);
        }

        State finishing(Outcome o) {
            List<Outcome> f = new ArrayList<>(finished);
            f.add(o);
            while (f.size() > 50) f.remove(0);
            return new State(telemetry, telemetryAt, online, null, f);
        }

        boolean finished(String taskId) {
            return finished.stream().anyMatch(o -> o.taskId().equals(taskId));
        }

        Outcome outcome(String taskId, int attempt) {
            for (Outcome o : finished) if (o.taskId().equals(taskId) && o.attempt() == attempt) return o;
            return null;
        }
    }

    /** How a task ended on this robot. */
    public record Outcome(String taskId, int attempt, JsonNode result, String error, boolean fault) implements JsonSerializable {}

    private final String robotId;
    private final Services svc;
    private final ActorContext<Command> ctx;
    private final TimerScheduler<Command> timers;
    /** The live state from reports, ahead of the persisted one. Copied into the state on each journaled event. */
    private JsonNode live;
    private Instant liveAt;
    private boolean fresh;
    private long reports;

    public static Behavior<Command> create(String robotId, Services svc) {
        return Behaviors.setup(ctx -> Behaviors.withTimers(timers -> new RobotEntity(robotId, svc, ctx, timers)));
    }

    private RobotEntity(String robotId, Services svc, ActorContext<Command> ctx, TimerScheduler<Command> timers) {
        super(PersistenceId.ofUniqueId(TYPE_KEY.name() + "|" + robotId),
                SupervisorStrategy.restartWithBackoff(Duration.ofMillis(100), Duration.ofSeconds(2), 0.2));
        this.robotId = robotId;
        this.svc = svc;
        this.ctx = ctx;
        this.timers = timers;
    }

    @SuppressWarnings("unchecked")
    private RobotType<Object, Object> type() {
        Services.Fleet f = svc.fleet(robotId);
        return f == null ? null : (RobotType<Object, Object>) f.type();
    }

    @Override
    public State emptyState() {
        return new State(null, null, false, null, List.of());
    }

    @Override
    public boolean shouldSnapshot(State state, Event event, long sequenceNr) {
        return true;
    }

    @Override
    public SignalHandler<State> signalHandler() {
        return newSignalHandlerBuilder().onSignal(RecoveryCompleted.instance(), s -> {
            // A null JsonNode field comes back from the journal as a JSON null node: no telemetry yet.
            live = Json.orNull(s.telemetry());
            liveAt = s.telemetryAt();
            fresh = false;
            updatePresence(s);
            if (s.job() != null && !s.job().sent() && s.job().queuedUntil() != null) armExpiry(s.job());
        }).build();
    }

    @Override
    public CommandHandler<Command, Event, State> commandHandler() {
        return newCommandHandlerBuilder().forAnyState()
                .onCommand(Report.class, this::onReport)
                .onCommand(Connection.class, (s, c) -> {
                    if (c.online() == s.online()) return Effect().none();
                    return Effect().persist(c.online() ? new WentOnline(now()) : new WentOffline(now())).thenRun(ns -> {
                        publish(c.online() ? "RobotOnline" : "RobotOffline", Json.object());
                        updatePresence(ns);
                        if (ns.online()) sendIfQueued(ns);
                    });
                })
                .onCommand(AssignTask.class, this::onAssign)
                .onCommand(Sent.class, (s, c) -> {
                    if (s.job() == null || !s.job().taskId().equals(c.taskId()) || s.job().sent()) return Effect().none();
                    if (c.error() != null) {
                        ctx.getLog().info("Robot {}: sending task {} failed, will send on reconnect: {}", robotId,
                                c.taskId(), c.error().toString());
                        return Effect().none();
                    }
                    return Effect().persist(new TaskSent(c.taskId(), now())).thenRun(ns -> timers.cancel("expire"));
                })
                .onCommand(Expire.class, (s, c) -> {
                    if (s.job() == null || !s.job().taskId().equals(c.taskId()) || s.job().sent()) return Effect().none();
                    Job j = s.job();
                    String reason = "ROBOT_OFFLINE: the robot did not come back within " + svc.robotQueueLimit;
                    return Effect().persist(new TaskFailed(j.taskId(), reason, false, now())).thenRun(ns -> {
                        publish("RobotTaskExpired", Json.object().put("taskId", j.taskId()));
                        tellWorkflow(j, null, reason, false);
                        updatePresence(ns);
                    });
                })
                .onCommand(CancelTask.class, (s, c) -> {
                    if (s.job() == null || !s.job().taskId().equals(c.taskId())) return Effect().none();
                    Job j = s.job();
                    return Effect().persist(new TaskCancelled(j.taskId(), now())).thenRun(ns -> {
                        send(new RobotCommand(RobotCommand.Kind.CANCEL, robotId, j.taskId(), j.key() + "/cancel", j.capability(), null), null);
                        publish("RobotTaskCancelled", Json.object().put("taskId", j.taskId()));
                        updatePresence(ns);
                    });
                })
                .onCommand(Get.class, (s, c) -> {
                    RobotType<Object, Object> t = type();
                    c.replyTo().tell(new RobotView(robotId, t == null ? null : t.name(), live, liveAt, !fresh, s.online(),
                            s.job() == null ? null : s.job().taskId(),
                            s.job() == null ? null : s.job().sent() ? "SENT" : "QUEUED", reports));
                    return Effect().none();
                })
                .onCommand(SimulateCrash.class, (s, c) -> {
                    if (svc.allowSimulatedCrash) throw new IllegalStateException("Simulated crash of robot " + robotId);
                    return Effect().none();
                })
                .build();
    }

    private Effect<Event, State> onReport(State s, Report c) {
        RobotType<Object, Object> t = type();
        if (t == null) return Effect().none();
        reports++;
        Object report;
        try {
            report = Json.convert(c.report(), t.reportClass());
            Object current = live == null ? t.initialState() : Json.convert(live, t.stateClass());
            live = Json.toJson(t.apply(current, report));
            liveAt = now();
            fresh = true;
        } catch (RuntimeException e) {
            ctx.getLog().warn("Robot {}: could not read a report: {}", robotId, e.toString());
            return Effect().none();
        }
        if (!s.online()) {
            // A report means the robot is reachable.
            ctx.getSelf().tell(new Connection(true));
        }
        Optional<TaskUpdate> u = t.taskUpdate(report);
        if (u.isEmpty()) return Effect().none();
        TaskUpdate up = u.get();
        Job j = s.job();
        if (j == null || !j.taskId().equals(up.taskId())) return Effect().none();
        return switch (up.status()) {
            case PROGRESS -> {
                publish("RobotTaskProgress", Json.object().put("taskId", j.taskId()));
                yield Effect().none();
            }
            case DONE -> Effect().persist(new TaskDone(j.taskId(), up.detail(), now())).thenRun(ns -> {
                publish("RobotTaskDone", Json.object().put("taskId", j.taskId()));
                tellWorkflow(j, up.detail() == null ? Json.object() : up.detail(), null, false);
                updatePresence(ns);
            });
            case FAULT, FAILED -> {
                boolean fault = up.status() == TaskUpdate.Status.FAULT;
                String reason = (fault ? "ROBOT_FAULT" : "ROBOT_FAILED") + (up.detail() == null ? "" : ": " + up.detail());
                yield Effect().persist(new TaskFailed(j.taskId(), reason, fault, now())).thenRun(ns -> {
                    publish(fault ? "RobotFault" : "RobotTaskFailed", Json.object().put("taskId", j.taskId()).put("reason", reason));
                    tellWorkflow(j, null, reason, fault);
                    updatePresence(ns);
                });
            }
        };
    }

    private Effect<Event, State> onAssign(State s, AssignTask c) {
        Job j = s.job();
        if (j != null && j.taskId().equals(c.taskId()) && j.attempt() == c.attempt()) {
            if (!j.sent() && s.online()) sendIfQueued(s); // a repeat after recovery
            return Effect().none();
        }
        Outcome done = s.outcome(c.taskId(), c.attempt());
        if (done != null) {
            // Asked again after it ended, as after the workflow's recovery: report the recorded outcome again.
            svc.sharding().entityRefFor(WorkflowEntity.TYPE_KEY, c.instanceId()).tell(new WorkflowCommand.RobotTaskFinished(
                    c.stepKey(), c.attempt(), robotId, done.result(), done.error(), done.fault()));
            return Effect().none();
        }
        Job asked = new Job(c.taskId(), c.instanceId(), c.stepKey(), c.attempt(), c.capability(), c.input(), false,
                now().plus(svc.robotQueueLimit));
        if (j != null) {
            tellWorkflow(asked, null, "ROBOT_BUSY: robot " + robotId + " holds task " + j.taskId(), false);
            return Effect().none();
        }
        RobotType<Object, Object> t = type();
        if (t != null) {
            Object st = live == null ? t.initialState() : Json.convert(live, t.stateClass());
            if (!t.canTake(st, c.capability(), c.input())) {
                tellWorkflow(asked, null, "ROBOT_CANNOT_TAKE: robot " + robotId + " cannot take this task now", false);
                return Effect().none();
            }
        }
        return Effect().persist(new TaskAccepted(asked, now())).thenRun(ns -> {
            publish("RobotTaskAccepted", Json.object().put("taskId", asked.taskId()).put("instanceId", asked.instanceId()));
            updatePresence(ns);
            if (ns.online()) sendIfQueued(ns);
            else armExpiry(asked);
        });
    }

    private void sendIfQueued(State s) {
        Job j = s.job();
        if (j == null || j.sent()) return;
        send(new RobotCommand(RobotCommand.Kind.ASSIGN, robotId, j.taskId(), j.key(), j.capability(), j.input()), j.taskId());
    }

    private void send(RobotCommand cmd, String sentTaskId) {
        Services.Fleet f = svc.fleet(robotId);
        if (f == null) return;
        java.util.concurrent.CompletableFuture<Void> fut;
        try {
            fut = f.connector().send(cmd).toCompletableFuture();
        } catch (RuntimeException e) {
            fut = java.util.concurrent.CompletableFuture.failedFuture(e);
        }
        if (sentTaskId != null) ctx.pipeToSelf(fut, (ok, err) -> new Sent(sentTaskId, err));
    }

    private void armExpiry(Job j) {
        long ms = Math.max(1, Duration.between(now(), j.queuedUntil()).toMillis());
        timers.startSingleTimer("expire", new Expire(j.taskId()), Duration.ofMillis(ms));
    }

    private void tellWorkflow(Job j, JsonNode result, String error, boolean fault) {
        svc.sharding().entityRefFor(WorkflowEntity.TYPE_KEY, j.instanceId())
                .tell(new WorkflowCommand.RobotTaskFinished(j.stepKey(), j.attempt(), robotId, result, error, fault));
    }

    private void updatePresence(State s) {
        Presence.State p = !s.online() ? Presence.State.OFFLINE : s.job() != null ? Presence.State.BUSY : Presence.State.AVAILABLE;
        ParticipantId id = ParticipantId.robot(robotId);
        Presence old = svc.presence.get(id);
        if (old.state() != p) svc.presence.set(id, new Presence(p, now(), now()));
    }

    private void publish(String kind, com.fasterxml.jackson.databind.node.ObjectNode data) {
        svc.activity.publish("robot", robotId, kind, data);
    }

    private Instant now() {
        return svc.clock.instant();
    }

    @Override
    public EventHandler<State, Event> eventHandler() {
        // Each journaled event also carries the live telemetry into the state, so the snapshot taken with it holds
        // the robot's last reported state. During recovery the live fields are empty and the snapshot's are kept.
        return newEventHandlerBuilder().forAnyState()
                .onEvent(TaskAccepted.class, (s, e) -> withLive(s).with(e.job()))
                .onEvent(TaskSent.class, (s, e) -> withLive(s).with(s.job() == null ? null : s.job().markSent()))
                .onEvent(TaskDone.class, (s, e) -> withLive(s).finishing(outcome(s, e.taskId(), e.result(), null, false)))
                .onEvent(TaskFailed.class, (s, e) -> withLive(s).finishing(outcome(s, e.taskId(), null, e.reason(), e.fault())))
                .onEvent(TaskCancelled.class, (s, e) -> withLive(s).finishing(outcome(s, e.taskId(), null, "CANCELLED", false)))
                .onEvent(WentOnline.class, (s, e) -> {
                    State l = withLive(s);
                    return new State(l.telemetry(), l.telemetryAt(), true, l.job(), l.finished());
                })
                .onEvent(WentOffline.class, (s, e) -> {
                    State l = withLive(s);
                    return new State(l.telemetry(), l.telemetryAt(), false, l.job(), l.finished());
                })
                .build();
    }

    private static Outcome outcome(State s, String taskId, JsonNode result, String error, boolean fault) {
        int attempt = s.job() != null && s.job().taskId().equals(taskId) ? s.job().attempt() : -1;
        return new Outcome(taskId, attempt, result, error, fault);
    }

    private State withLive(State s) {
        if (live == null) return s;
        return new State(live, liveAt, s.online(), s.job(), s.finished());
    }
}
