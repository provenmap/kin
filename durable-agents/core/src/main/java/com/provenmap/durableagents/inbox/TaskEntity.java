package com.provenmap.durableagents.inbox;

import com.provenmap.durableagents.internal.JsonSerializable;
import com.provenmap.durableagents.internal.Services;
import com.provenmap.durableagents.participant.ParticipantId;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityTypeKey;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.persistence.typed.RecoveryCompleted;
import org.apache.pekko.persistence.typed.javadsl.CommandHandler;
import org.apache.pekko.persistence.typed.javadsl.EventHandler;
import org.apache.pekko.persistence.typed.javadsl.EventSourcedBehavior;
import org.apache.pekko.persistence.typed.javadsl.SignalHandler;

/**
 * One human task, sharded by task id: where it waits, who holds it, and whether it is still open.
 * It is the source of truth; the inbox entities are lists it keeps in step. After recovery it places the task
 * again, which the inboxes ignore when nothing changed.
 */
public final class TaskEntity extends EventSourcedBehavior<TaskEntity.Command, TaskEntity.Event, TaskEntity.State> {

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "durable-agents-task");

    public sealed interface Command extends JsonSerializable {}

    public record Open(HumanTask task) implements Command {}

    public record Close(String closedBy) implements Command {}

    /**
     * Places an open task somewhere else: another role when {@code assignee} is null (escalation),
     * otherwise that participant (reassignment). A null role keeps the current one.
     */
    public record Reassign(String role, ParticipantId assignee, java.time.Instant deadline) implements Command {}

    public record Accept(String by, ActorRef<Ack> replyTo) implements Command {}

    public record Delegate(String by, ParticipantId to, ActorRef<Ack> replyTo) implements Command {}

    /** Whether {@code decidedBy} may decide the task: anyone for a role's task, else the assignee or their delegate. */
    public record CheckDecider(String decidedBy, ActorRef<Ack> replyTo) implements Command {}

    public record Get(ActorRef<State> replyTo) implements Command {}

    public record Ack(boolean accepted, String message) implements JsonSerializable {}

    public sealed interface Event extends JsonSerializable {}

    public record TaskOpened(HumanTask task) implements Event {}

    public record TaskClosed(String closedBy) implements Event {}

    public record TaskMoved(HumanTask task) implements Event {}

    public record TaskAccepted(ParticipantId by) implements Event {}

    public record TaskDelegated(ParticipantId from, ParticipantId to) implements Event {}

    /**
     * @param acceptedBy the assignee or delegate who accepted it, if anyone has
     * @param delegate   who the assignee passed it to, if anyone
     */
    public record State(HumanTask task, boolean open, String closedBy, ParticipantId acceptedBy, ParticipantId delegate)
            implements JsonSerializable {

        /** The participant holding the task now, or null when it waits in a role's inbox. */
        public ParticipantId holder() {
            if (task == null) return null;
            return delegate != null ? delegate : task.assignee();
        }

        public String inboxId() {
            if (task == null) return null;
            return delegate != null ? Inboxes.of(delegate) : task.inboxId();
        }

        public HumanTask placed() {
            return delegate != null ? task.withAssignee(delegate, task.deadline()) : task;
        }

        boolean mayAct(String who) {
            return matches(task.assignee(), who) || matches(delegate, who);
        }
    }

    static boolean matches(ParticipantId p, String who) {
        return p != null && who != null && (who.equals(p.toString()) || who.equals(p.id()));
    }

    private final Services svc;

    public static Behavior<Command> create(String taskId, Services svc) {
        return Behaviors.setup(ctx -> new TaskEntity(PersistenceId.ofUniqueId(TYPE_KEY.name() + "|" + taskId), svc));
    }

    private TaskEntity(PersistenceId id, Services svc) {
        super(id);
        this.svc = svc;
    }

    @Override
    public State emptyState() {
        return new State(null, false, null, null, null);
    }

    @Override
    public CommandHandler<Command, Event, State> commandHandler() {
        return newCommandHandlerBuilder().forAnyState()
                .onCommand(Open.class, (s, c) -> {
                    if (s.open() && c.task().equals(s.task())) return Effect().none();
                    return Effect().persist(new TaskOpened(c.task())).thenRun(ns -> placed(s, ns));
                })
                .onCommand(Close.class, (s, c) -> s.open()
                        ? Effect().persist(new TaskClosed(c.closedBy())).thenRun(ns -> placed(s, ns))
                        : Effect().none())
                .onCommand(Reassign.class, (s, c) -> {
                    if (!s.open()) return Effect().none();
                    HumanTask moved = c.assignee() != null
                            ? s.task().withAssignee(c.assignee(), c.deadline())
                            : s.task().withRole(c.role() != null ? c.role() : s.task().role(), c.deadline());
                    if (c.role() != null && c.assignee() != null) moved = moved.withRole(c.role(), c.deadline()).withAssignee(c.assignee(), c.deadline());
                    if (moved.equals(s.task()) && s.delegate() == null) return Effect().none();
                    return Effect().persist(new TaskMoved(moved)).thenRun(ns -> placed(s, ns));
                })
                .onCommand(Accept.class, (s, c) -> {
                    if (!s.open()) return Effect().reply(c.replyTo(), new Ack(false, "The task is not open"));
                    if (s.task().assignee() == null) {
                        return Effect().reply(c.replyTo(), new Ack(false, "The task waits in a role's inbox; it has no assignee to accept it"));
                    }
                    if (!s.mayAct(c.by())) return Effect().reply(c.replyTo(), new Ack(false, c.by() + " does not hold this task"));
                    ParticipantId by = matches(s.delegate(), c.by()) ? s.delegate() : s.task().assignee();
                    if (by.equals(s.acceptedBy())) return Effect().reply(c.replyTo(), new Ack(true, "Already accepted"));
                    return Effect().persist(new TaskAccepted(by)).thenReply(c.replyTo(), ns -> new Ack(true, "Accepted"));
                })
                .onCommand(Delegate.class, (s, c) -> {
                    if (!s.open()) return Effect().reply(c.replyTo(), new Ack(false, "The task is not open"));
                    if (!matches(s.task().assignee(), c.by())) {
                        return Effect().reply(c.replyTo(), new Ack(false, "Only the assignee can delegate this task"));
                    }
                    if (c.to().equals(s.delegate())) return Effect().reply(c.replyTo(), new Ack(true, "Already delegated"));
                    return Effect().persist(new TaskDelegated(s.task().assignee(), c.to()))
                            .thenRun(ns -> placed(s, ns))
                            .thenReply(c.replyTo(), ns -> new Ack(true, "Delegated to " + c.to()));
                })
                .onCommand(CheckDecider.class, (s, c) -> {
                    if (!s.open() || s.task().assignee() == null || s.mayAct(c.decidedBy())) {
                        return Effect().reply(c.replyTo(), new Ack(true, "ok"));
                    }
                    return Effect().reply(c.replyTo(), new Ack(false, "Task " + s.task().taskId() + " is assigned to "
                            + s.holder() + "; " + c.decidedBy() + " cannot decide it"));
                })
                .onCommand(Get.class, (s, c) -> Effect().reply(c.replyTo(), s))
                .build();
    }

    @Override
    public EventHandler<State, Event> eventHandler() {
        return newEventHandlerBuilder().forAnyState()
                .onEvent(TaskOpened.class, (s, e) -> new State(e.task(), true, null, null, null))
                .onEvent(TaskClosed.class, (s, e) -> new State(s.task(), false, e.closedBy(), s.acceptedBy(), s.delegate()))
                .onEvent(TaskMoved.class, (s, e) -> new State(e.task(), true, null, null, null))
                .onEvent(TaskAccepted.class, (s, e) -> new State(s.task(), s.open(), s.closedBy(), e.by(), s.delegate()))
                .onEvent(TaskDelegated.class, (s, e) -> new State(s.task(), s.open(), s.closedBy(), null, e.to()))
                .build();
    }

    @Override
    public SignalHandler<State> signalHandler() {
        return newSignalHandlerBuilder()
                .onSignal(RecoveryCompleted.instance(), s -> {
                    if (s.task() == null) return;
                    if (s.open()) svc.placeTask(s.inboxId(), s.placed());
                    else svc.unplaceTask(s.inboxId(), s.task().taskId());
                })
                .build();
    }

    /** Keeps the inboxes and the holders' open-task counts in step with a change from {@code before} to {@code after}. */
    private void placed(State before, State after) {
        String oldInbox = before.open() ? before.inboxId() : null;
        String newInbox = after.open() ? after.inboxId() : null;
        if (oldInbox != null && !oldInbox.equals(newInbox)) svc.unplaceTask(oldInbox, before.task().taskId());
        if (newInbox != null) svc.placeTask(newInbox, after.placed());
        ParticipantId oldHolder = before.open() ? before.holder() : null;
        ParticipantId newHolder = after.open() ? after.holder() : null;
        if (oldHolder != null && !oldHolder.equals(newHolder)) svc.presence.addWork(oldHolder, -1);
        if (newHolder != null && !newHolder.equals(oldHolder)) svc.presence.addWork(newHolder, 1);
    }
}
