package com.provenmap.kin.robot.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.internal.JsonSerializable;
import com.provenmap.kin.internal.Services;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.participant.ParticipantId;
import com.provenmap.kin.participant.Presence;
import com.provenmap.kin.robot.RobotCommand;
import com.provenmap.kin.robot.RobotType;
import com.provenmap.kin.robot.RobotView;
import com.provenmap.kin.robot.TaskUpdate;
import com.provenmap.kin.workflow.internal.WorkflowCommand;
import com.provenmap.kin.workflow.internal.WorkflowEntity;
import org.apache.pekko.Done;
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
 *
 * <p>A robot is either listed by its connector at startup or enrolled at run time; an enrolled robot's type is
 * journaled, so every node finds its fleet. An online robot that sends nothing for the fleet's silence limit goes
 * offline.
 */
public final class RobotEntity extends EventSourcedBehavior<RobotEntity.Command, RobotEntity.Event, RobotEntity.State> {

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "kin-robot");

    public sealed interface Command extends JsonSerializable {}

    public record Report(JsonNode report) implements Command {}

    public record Connection(boolean online) implements Command {}

    /**
     * The robot connected and said what it holds. {@code heldTaskIds} are the tasks it is working on or has an
     * unacknowledged final update for; null when the connector cannot tell.
     */
    public record Connected(List<String> heldTaskIds, boolean paused) implements Command {
        public Connected {
            heldTaskIds = heldTaskIds == null ? null : List.copyOf(heldTaskIds);
        }
    }

    /** Tells the robot to hold its work, or to go on. A paused robot is not chosen for new tasks. */
    public record Pause(boolean paused, ActorRef<Done> replyTo) implements Command {}

    public record ControlSent(int seq, Throwable error) implements Command {}

    public record ResendControl(int seq) implements Command {}

    public record AssignTask(String taskId, String instanceId, String stepKey, int attempt, String capability,
                             JsonNode input) implements Command {}

    public record CancelTask(String taskId) implements Command {}

    public record Expire(String taskId) implements Command {}

    public record Sent(String taskId, Throwable error) implements Command {}

    /** A task update sent as its own message. The reply comes once the update is recorded, or at once if ignored. */
    public record Update(TaskUpdate update, ActorRef<Done> replyTo) implements Command {}

    public record Heartbeat() implements Command {}

    public record SilenceCheck() implements Command {}

    public record Resend(String taskId) implements Command {}

    /** Records the robot's type, so a robot that no connector listed at startup finds its fleet on any node. */
    public record Enrol(String type, ActorRef<Done> replyTo) implements Command {}

    /** Fails the task the robot holds, so the step's retry gives it to another robot. */
    public record Retire(ActorRef<Done> replyTo) implements Command {}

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

    public record Enrolled(String type, Instant at) implements Event {}

    /** A milestone the robot reported for the task it holds. */
    public record TaskMilestone(String taskId, JsonNode detail, Instant at, String updateId) implements Event {}

    public record PauseChanged(boolean paused, Instant at) implements Event {}

    /** One recorded milestone of a task. */
    public record Milestone(Instant at, JsonNode detail, String updateId) implements JsonSerializable {}

    /** The task a robot holds. {@code queuedUntil} is when an unsent command expires. */
    public record Job(String taskId, String instanceId, String stepKey, int attempt, String capability, JsonNode input,
                      boolean sent, Instant queuedUntil, List<Milestone> milestones) implements JsonSerializable {
        /** The most milestones kept for one task; older ones are dropped. */
        static final int MILESTONES_KEPT = 20;

        public Job {
            milestones = milestones == null ? List.of() : List.copyOf(milestones);
        }

        Job markSent() {
            return new Job(taskId, instanceId, stepKey, attempt, capability, input, true, queuedUntil, milestones);
        }

        Job with(Milestone m) {
            List<Milestone> l = new ArrayList<>(milestones);
            l.add(m);
            while (l.size() > MILESTONES_KEPT) l.remove(0);
            return new Job(taskId, instanceId, stepKey, attempt, capability, input, sent, queuedUntil, l);
        }

        /** With an update id: recorded under that id. Without: equal to the milestone before it. */
        boolean hasMilestone(String updateId, JsonNode detail) {
            if (updateId != null) return milestones.stream().anyMatch(m -> updateId.equals(m.updateId()));
            return !milestones.isEmpty() && detail.equals(milestones.get(milestones.size() - 1).detail());
        }

        String key() {
            return taskId + "/a" + attempt;
        }
    }

    /**
     * @param telemetry the robot's state from its last report, as saved in the latest snapshot
     * @param finished  recent tasks already done, failed or cancelled; their late updates are ignored, and a repeated
     *                  assignment gets the recorded outcome again
     * @param type      the robot type's name for a robot enrolled at run time; null for one its connector lists
     * @param paused    true while an operator has paused the robot
     * @param pauseSeq  counts pause and resume changes; part of the idempotency key of the command sent for each
     */
    public record State(JsonNode telemetry, Instant telemetryAt, boolean online, Job job, List<Outcome> finished,
                        String type, boolean paused, int pauseSeq) implements JsonSerializable {
        public State {
            telemetry = Json.orNull(telemetry);
            finished = finished == null ? List.of() : List.copyOf(finished);
        }

        State with(Job j) {
            return new State(telemetry, telemetryAt, online, j, finished, type, paused, pauseSeq);
        }

        State paused(boolean nowPaused) {
            return new State(telemetry, telemetryAt, online, job, finished, type, nowPaused, pauseSeq + 1);
        }

        State finishing(Outcome o) {
            List<Outcome> f = new ArrayList<>(finished);
            f.add(o);
            while (f.size() > 50) f.remove(0);
            return new State(telemetry, telemetryAt, online, null, f, type, paused, pauseSeq);
        }

        State online(boolean nowOnline) {
            return new State(telemetry, telemetryAt, nowOnline, job, finished, type, paused, pauseSeq);
        }

        State ofType(String newType) {
            return new State(telemetry, telemetryAt, online, job, finished, newType, paused, pauseSeq);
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
    public record Outcome(String taskId, int attempt, JsonNode result, String error, boolean fault,
                          List<Milestone> milestones) implements JsonSerializable {
        public Outcome {
            milestones = milestones == null ? List.of() : List.copyOf(milestones);
        }
    }

    private final String robotId;
    private final Services svc;
    private final ActorContext<Command> ctx;
    private final TimerScheduler<Command> timers;
    /** The live state from reports, ahead of the persisted one. Copied into the state on each journaled event. */
    private JsonNode live;
    private Instant liveAt;
    private boolean fresh;
    private long reports;
    /** When the robot last sent anything: a report, a task update, a heartbeat or a connection change. */
    private Instant lastHeard;
    /** A sent task the robot said it no longer holds; it is being sent again. */
    private String redeliver;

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

    private Services.Fleet fleet(State s) {
        return svc.fleetFor(robotId, s.type());
    }

    @SuppressWarnings("unchecked")
    private RobotType<Object, Object> type(State s) {
        Services.Fleet f = fleet(s);
        return f == null ? null : (RobotType<Object, Object>) f.type();
    }

    /** How long an online robot may send nothing; null when the check is off. */
    private Duration silenceLimit(State s) {
        Services.Fleet f = fleet(s);
        Duration d = f == null ? null : f.connector().silenceLimit();
        if (d == null) d = svc.robotSilenceLimit;
        return d == null || d.isZero() || d.isNegative() ? null : d;
    }

    @Override
    public State emptyState() {
        return new State(null, null, false, null, List.of(), null, false, 0);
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
            lastHeard = now();
            updatePresence(s);
            watchSilence(s);
            if (s.job() != null && !s.job().sent() && s.job().queuedUntil() != null) armExpiry(s.job());
        }).build();
    }

    @Override
    public CommandHandler<Command, Event, State> commandHandler() {
        return newCommandHandlerBuilder().forAnyState()
                .onCommand(Report.class, this::onReport)
                .onCommand(Connection.class, (s, c) -> {
                    if (c.online()) lastHeard = now();
                    return onConnection(s, c.online());
                })
                .onCommand(Connected.class, this::onConnected)
                .onCommand(Pause.class, (s, c) -> {
                    if (c.paused() == s.paused()) return Effect().reply(c.replyTo(), Done.getInstance());
                    return Effect().persist(new PauseChanged(c.paused(), now())).thenRun(ns -> {
                        publish(c.paused() ? "RobotPaused" : "RobotResumed", Json.object());
                        updatePresence(ns);
                        sendControl(ns);
                    }).thenReply(c.replyTo(), ns -> Done.getInstance());
                })
                .onCommand(ControlSent.class, (s, c) -> {
                    if (c.error() != null && c.seq() == s.pauseSeq() && s.online()) {
                        timers.startSingleTimer("resend-control", new ResendControl(c.seq()), svc.robotSendRetry);
                    }
                    return Effect().none();
                })
                .onCommand(ResendControl.class, (s, c) -> {
                    if (c.seq() == s.pauseSeq() && s.online()) sendControl(s);
                    return Effect().none();
                })
                .onCommand(Update.class, (s, c) -> {
                    heard(s);
                    return onTaskUpdate(s, c.update(), c.replyTo());
                })
                .onCommand(Heartbeat.class, (s, c) -> {
                    heard(s);
                    return Effect().none();
                })
                .onCommand(SilenceCheck.class, (s, c) -> {
                    Duration limit = silenceLimit(s);
                    if (!s.online() || limit == null || lastHeard == null) return Effect().none();
                    if (Duration.between(lastHeard, now()).compareTo(limit) <= 0) return Effect().none();
                    ctx.getLog().info("Robot {}: nothing received for {}, now offline", robotId, limit);
                    return onConnection(s, false);
                })
                .onCommand(Resend.class, (s, c) -> {
                    if (s.job() != null && s.job().taskId().equals(c.taskId()) && s.online()
                            && (!s.job().sent() || c.taskId().equals(redeliver))) sendJob(s);
                    return Effect().none();
                })
                .onCommand(Enrol.class, (s, c) -> {
                    if (c.type().equals(s.type())) return Effect().reply(c.replyTo(), Done.getInstance());
                    return Effect().persist(new Enrolled(c.type(), now())).thenReply(c.replyTo(), ns -> Done.getInstance());
                })
                .onCommand(Retire.class, (s, c) -> {
                    Job j = s.job();
                    if (j == null) return Effect().reply(c.replyTo(), Done.getInstance());
                    String reason = "ROBOT_RETIRED: robot " + robotId + " was retired";
                    return Effect().persist(new TaskFailed(j.taskId(), reason, false, now())).thenRun(ns -> {
                        timers.cancel("expire");
                        timers.cancel("resend");
                        send(ns, new RobotCommand(RobotCommand.Kind.CANCEL, robotId, j.taskId(), j.key() + "/cancel", j.capability(), null), null);
                        publish("RobotTaskFailed", Json.object().put("taskId", j.taskId()).put("reason", reason));
                        tellWorkflow(j, null, reason, false);
                        updatePresence(ns);
                    }).thenReply(c.replyTo(), ns -> Done.getInstance());
                })
                .onCommand(AssignTask.class, this::onAssign)
                .onCommand(Sent.class, (s, c) -> {
                    if (s.job() == null || !s.job().taskId().equals(c.taskId())) return Effect().none();
                    if (s.job().sent()) {
                        // A task sent again after the robot reconnected without it.
                        if (!c.taskId().equals(redeliver)) return Effect().none();
                        if (c.error() == null) redeliver = null;
                        else if (s.online()) timers.startSingleTimer("resend", new Resend(c.taskId()), svc.robotSendRetry);
                        return Effect().none();
                    }
                    if (c.error() != null) {
                        ctx.getLog().info("Robot {}: sending task {} failed, will send again: {}", robotId,
                                c.taskId(), c.error().toString());
                        // The robot counts as online but the command did not arrive: try again, and give up when the
                        // task has waited its limit.
                        armExpiry(s.job());
                        if (s.online()) timers.startSingleTimer("resend", new Resend(c.taskId()), svc.robotSendRetry);
                        return Effect().none();
                    }
                    return Effect().persist(new TaskSent(c.taskId(), now())).thenRun(ns -> {
                        timers.cancel("expire");
                        timers.cancel("resend");
                    });
                })
                .onCommand(Expire.class, (s, c) -> {
                    if (s.job() == null || !s.job().taskId().equals(c.taskId()) || s.job().sent()) return Effect().none();
                    Job j = s.job();
                    String reason = "ROBOT_OFFLINE: the task could not be sent to the robot within " + svc.robotQueueLimit;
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
                        timers.cancel("expire");
                        timers.cancel("resend");
                        send(ns, new RobotCommand(RobotCommand.Kind.CANCEL, robotId, j.taskId(), j.key() + "/cancel", j.capability(), null), null);
                        publish("RobotTaskCancelled", Json.object().put("taskId", j.taskId()));
                        updatePresence(ns);
                    });
                })
                .onCommand(Get.class, (s, c) -> {
                    RobotType<Object, Object> t = type(s);
                    c.replyTo().tell(new RobotView(robotId, t == null ? null : t.name(), live, liveAt, !fresh, s.online(),
                            s.job() == null ? null : s.job().taskId(),
                            s.job() == null ? null : s.job().sent() ? "SENT" : "QUEUED", reports, s.paused(),
                            s.job() == null ? List.of() : s.job().milestones().stream().map(Milestone::detail).toList()));
                    return Effect().none();
                })
                .onCommand(SimulateCrash.class, (s, c) -> {
                    if (svc.allowSimulatedCrash) throw new IllegalStateException("Simulated crash of robot " + robotId);
                    return Effect().none();
                })
                .build();
    }

    private Effect<Event, State> onConnection(State s, boolean online) {
        if (online == s.online()) return Effect().none();
        return Effect().persist(online ? new WentOnline(now()) : new WentOffline(now())).thenRun(ns -> {
            publish(online ? "RobotOnline" : "RobotOffline", Json.object());
            updatePresence(ns);
            watchSilence(ns);
            if (ns.online()) {
                sendIfQueued(ns);
                if (ns.paused()) sendControl(ns);
            } else {
                timers.cancel("resend");
                if (ns.job() != null && !ns.job().sent()) armExpiry(ns.job());
            }
        });
    }

    /**
     * The reconnect merge. A sent task the robot no longer holds is sent again with its idempotency key. A task the
     * robot holds that this entity has closed is cancelled on the robot. The pause state is sent when it differs.
     */
    private Effect<Event, State> onConnected(State s, Connected c) {
        lastHeard = now();
        if (s.online()) {
            merge(s, c);
            return Effect().none();
        }
        return Effect().persist(new WentOnline(now())).thenRun(ns -> {
            publish("RobotOnline", Json.object());
            updatePresence(ns);
            watchSilence(ns);
            sendIfQueued(ns);
            merge(ns, c);
        });
    }

    private void merge(State s, Connected c) {
        Job j = s.job();
        if (c.heldTaskIds() != null) {
            if (j != null && j.sent() && !c.heldTaskIds().contains(j.taskId())) {
                ctx.getLog().info("Robot {}: reconnected without task {}, sending it again", robotId, j.taskId());
                redeliver = j.taskId();
                sendJob(s);
            }
            for (String held : c.heldTaskIds()) {
                if (j != null && j.taskId().equals(held)) continue;
                send(s, new RobotCommand(RobotCommand.Kind.CANCEL, robotId, held, held + "/closed", null, null), null);
            }
        }
        if (s.paused() || c.paused()) sendControl(s);
    }

    /** Sends the current pause state: PAUSE or RESUME, with the same key until the state changes again. */
    private void sendControl(State s) {
        if (!s.online()) return;
        Services.Fleet f = fleet(s);
        if (f == null) return;
        RobotCommand cmd = new RobotCommand(s.paused() ? RobotCommand.Kind.PAUSE : RobotCommand.Kind.RESUME, robotId,
                s.job() == null ? null : s.job().taskId(), robotId + "/pause#" + s.pauseSeq(), null, null);
        java.util.concurrent.CompletableFuture<Void> fut;
        try {
            fut = f.connector().send(cmd).toCompletableFuture();
        } catch (RuntimeException e) {
            fut = java.util.concurrent.CompletableFuture.failedFuture(e);
        }
        int seq = s.pauseSeq();
        ctx.pipeToSelf(fut, (ok, err) -> new ControlSent(seq, err));
    }

    /** Anything from the robot means it is reachable. */
    private void heard(State s) {
        lastHeard = now();
        if (!s.online()) ctx.getSelf().tell(new Connection(true));
    }

    private void watchSilence(State s) {
        Duration limit = silenceLimit(s);
        if (!s.online() || limit == null) {
            timers.cancel("silence");
            return;
        }
        Duration every = limit.dividedBy(2).compareTo(Duration.ofMillis(20)) < 0 ? Duration.ofMillis(20) : limit.dividedBy(2);
        timers.startTimerWithFixedDelay("silence", new SilenceCheck(), every);
    }

    private Effect<Event, State> onReport(State s, Report c) {
        RobotType<Object, Object> t = type(s);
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
        heard(s);
        Optional<TaskUpdate> u = t.taskUpdate(report);
        if (u.isEmpty()) return Effect().none();
        return onTaskUpdate(s, u.get(), null);
    }

    /**
     * Records a task update. {@code recorded} is told once the update is in the journal, or at once when there is
     * nothing to record: progress, a repeat, or an update for a task this robot does not hold.
     */
    private Effect<Event, State> onTaskUpdate(State s, TaskUpdate up, ActorRef<Done> recorded) {
        Job j = s.job();
        if (j == null || !j.taskId().equals(up.taskId())) {
            if (recorded != null) recorded.tell(Done.getInstance());
            return Effect().none();
        }
        return switch (up.status()) {
            case PROGRESS -> {
                publish("RobotTaskProgress", Json.object().put("taskId", j.taskId()));
                if (recorded != null) recorded.tell(Done.getInstance());
                yield Effect().none();
            }
            case MILESTONE -> {
                JsonNode detail = up.detail() == null ? Json.object() : up.detail();
                if (j.hasMilestone(up.updateId(), detail)) {
                    // Sent again because the acknowledgement was lost.
                    if (recorded != null) recorded.tell(Done.getInstance());
                    yield Effect().none();
                }
                yield Effect().persist(new TaskMilestone(j.taskId(), detail, now(), up.updateId())).thenRun(ns -> {
                    com.fasterxml.jackson.databind.node.ObjectNode data = Json.object().put("taskId", j.taskId())
                            .put("instanceId", j.instanceId()).put("stepKey", j.stepKey());
                    data.set("detail", detail);
                    publish("RobotTaskMilestone", data);
                    if (recorded != null) recorded.tell(Done.getInstance());
                });
            }
            case DONE -> Effect().persist(new TaskDone(j.taskId(), up.detail(), now())).thenRun(ns -> {
                timers.cancel("expire");
                timers.cancel("resend");
                publish("RobotTaskDone", Json.object().put("taskId", j.taskId()));
                tellWorkflow(j, up.detail() == null ? Json.object() : up.detail(), null, false);
                updatePresence(ns);
                if (recorded != null) recorded.tell(Done.getInstance());
            });
            case FAULT, FAILED -> {
                boolean fault = up.status() == TaskUpdate.Status.FAULT;
                String reason = (fault ? "ROBOT_FAULT" : "ROBOT_FAILED") + (up.detail() == null ? "" : ": " + up.detail());
                yield Effect().persist(new TaskFailed(j.taskId(), reason, fault, now())).thenRun(ns -> {
                    timers.cancel("expire");
                    timers.cancel("resend");
                    publish(fault ? "RobotFault" : "RobotTaskFailed", Json.object().put("taskId", j.taskId()).put("reason", reason));
                    tellWorkflow(j, null, reason, fault);
                    updatePresence(ns);
                    if (recorded != null) recorded.tell(Done.getInstance());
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
                    c.stepKey(), c.attempt(), robotId, done.result(), done.error(), done.fault(), milestones(done.milestones())));
            return Effect().none();
        }
        Job asked = new Job(c.taskId(), c.instanceId(), c.stepKey(), c.attempt(), c.capability(), c.input(), false,
                now().plus(svc.robotQueueLimit), List.of());
        if (s.paused() && j == null) {
            tellWorkflow(asked, null, "ROBOT_CANNOT_TAKE: robot " + robotId + " is paused", false);
            return Effect().none();
        }
        if (j != null) {
            tellWorkflow(asked, null, "ROBOT_BUSY: robot " + robotId + " holds task " + j.taskId(), false);
            return Effect().none();
        }
        RobotType<Object, Object> t = type(s);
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
        sendJob(s);
    }

    private void sendJob(State s) {
        Job j = s.job();
        if (j == null) return;
        send(s, new RobotCommand(RobotCommand.Kind.ASSIGN, robotId, j.taskId(), j.key(), j.capability(), j.input()), j.taskId());
    }

    private void send(State s, RobotCommand cmd, String sentTaskId) {
        Services.Fleet f = fleet(s);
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
        if (j == null || j.queuedUntil() == null) return;
        long ms = Math.max(1, Duration.between(now(), j.queuedUntil()).toMillis());
        timers.startSingleTimer("expire", new Expire(j.taskId()), Duration.ofMillis(ms));
    }

    private void tellWorkflow(Job j, JsonNode result, String error, boolean fault) {
        svc.sharding().entityRefFor(WorkflowEntity.TYPE_KEY, j.instanceId())
                .tell(new WorkflowCommand.RobotTaskFinished(j.stepKey(), j.attempt(), robotId, result, error, fault,
                        milestones(j.milestones())));
    }

    private void updatePresence(State s) {
        Presence.State p = !s.online() ? Presence.State.OFFLINE : s.job() != null ? Presence.State.BUSY
                : s.paused() ? Presence.State.AWAY : Presence.State.AVAILABLE;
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
                .onEvent(WentOnline.class, (s, e) -> withLive(s).online(true))
                .onEvent(WentOffline.class, (s, e) -> withLive(s).online(false))
                .onEvent(Enrolled.class, (s, e) -> withLive(s).ofType(e.type()))
                .onEvent(TaskMilestone.class, (s, e) -> s.job() == null || !s.job().taskId().equals(e.taskId()) ? s
                        : withLive(s).with(s.job().with(new Milestone(e.at(), e.detail(), e.updateId()))))
                .onEvent(PauseChanged.class, (s, e) -> withLive(s).paused(e.paused()))
                .build();
    }

    private static Outcome outcome(State s, String taskId, JsonNode result, String error, boolean fault) {
        boolean held = s.job() != null && s.job().taskId().equals(taskId);
        return new Outcome(taskId, held ? s.job().attempt() : -1, result, error, fault, held ? s.job().milestones() : List.of());
    }

    /** Milestones as the workflow gets them: {@code [{at, detail}]}, or null when there are none. */
    private static JsonNode milestones(List<Milestone> list) {
        if (list == null || list.isEmpty()) return null;
        com.fasterxml.jackson.databind.node.ArrayNode out = Json.array();
        for (Milestone m : list) {
            com.fasterxml.jackson.databind.node.ObjectNode o = out.addObject().put("at", m.at().toString());
            o.set("detail", m.detail());
        }
        return out;
    }

    private State withLive(State s) {
        if (live == null) return s;
        return new State(live, liveAt, s.online(), s.job(), s.finished(), s.type(), s.paused(), s.pauseSeq());
    }
}
