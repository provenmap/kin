package io.durableagents.inbox;

import io.durableagents.internal.JsonSerializable;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityTypeKey;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.persistence.typed.javadsl.CommandHandler;
import org.apache.pekko.persistence.typed.javadsl.EventHandler;
import org.apache.pekko.persistence.typed.javadsl.EventSourcedBehavior;
import org.apache.pekko.persistence.typed.javadsl.RetentionCriteria;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The open human tasks, as one event-sourced entity. Opening and closing are idempotent by task id,
 * so agents and workflows can repeat them after recovery.
 */
public final class TaskInboxEntity extends EventSourcedBehavior<TaskInboxEntity.Command, TaskInboxEntity.Event, TaskInboxEntity.State> {

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "durable-agents-inbox");
    public static final String ENTITY_ID = "all";

    public sealed interface Command extends JsonSerializable {}

    public record Open(HumanTask task) implements Command {}

    public record Close(String taskId, String closedBy) implements Command {}

    /** Moves an open task to another role, for escalation. */
    public record Reassign(String taskId, String role, java.time.Instant deadline) implements Command {}

    public record List_(String role, ActorRef<OpenTasks> replyTo) implements Command {}

    public record OpenTasks(List<HumanTask> tasks) implements JsonSerializable {}

    public sealed interface Event extends JsonSerializable {}

    public record TaskOpened(HumanTask task) implements Event {}

    public record TaskClosed(String taskId, String closedBy) implements Event {}

    public record TaskReassigned(String taskId, String role, java.time.Instant deadline) implements Event {}

    public record State(Map<String, HumanTask> open) implements JsonSerializable {
        public State {
            open = open == null ? new LinkedHashMap<>() : open;
        }

        State with(HumanTask t) {
            Map<String, HumanTask> m = new LinkedHashMap<>(open);
            m.put(t.taskId(), t);
            return new State(m);
        }

        State without(String id) {
            Map<String, HumanTask> m = new LinkedHashMap<>(open);
            m.remove(id);
            return new State(m);
        }
    }

    public static Behavior<Command> create(String entityId) {
        return new TaskInboxEntity(PersistenceId.ofUniqueId(TYPE_KEY.name() + "|" + entityId));
    }

    private TaskInboxEntity(PersistenceId id) {
        super(id);
    }

    @Override
    public State emptyState() {
        return new State(new LinkedHashMap<>());
    }

    @Override
    public CommandHandler<Command, Event, State> commandHandler() {
        return newCommandHandlerBuilder().forAnyState()
                .onCommand(Open.class, (s, c) -> {
                    HumanTask existing = s.open().get(c.task().taskId());
                    if (existing != null && existing.equals(c.task())) return Effect().none();
                    return Effect().persist(new TaskOpened(c.task()));
                })
                .onCommand(Close.class, (s, c) -> s.open().containsKey(c.taskId())
                        ? Effect().persist(new TaskClosed(c.taskId(), c.closedBy()))
                        : Effect().none())
                .onCommand(Reassign.class, (s, c) -> s.open().containsKey(c.taskId())
                        ? Effect().persist(new TaskReassigned(c.taskId(), c.role(), c.deadline()))
                        : Effect().none())
                .onCommand(List_.class, (s, c) -> {
                    List<HumanTask> out = new ArrayList<>();
                    for (HumanTask t : s.open().values()) {
                        if (c.role() == null || c.role().equals(t.role())) out.add(t);
                    }
                    c.replyTo().tell(new OpenTasks(out));
                    return Effect().none();
                })
                .build();
    }

    @Override
    public EventHandler<State, Event> eventHandler() {
        return newEventHandlerBuilder().forAnyState()
                .onEvent(TaskOpened.class, (s, e) -> s.with(e.task()))
                .onEvent(TaskClosed.class, (s, e) -> s.without(e.taskId()))
                .onEvent(TaskReassigned.class, (s, e) -> s.with(s.open().get(e.taskId()).withRole(e.role(), e.deadline())))
                .build();
    }

    @Override
    public RetentionCriteria retentionCriteria() {
        return RetentionCriteria.snapshotEvery(200, 2);
    }
}
