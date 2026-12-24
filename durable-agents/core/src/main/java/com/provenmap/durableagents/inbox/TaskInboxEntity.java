package com.provenmap.durableagents.inbox;

import com.provenmap.durableagents.internal.JsonSerializable;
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
 * The open tasks of one inbox: a role ({@code role|finance}) or a participant ({@code person|p-381}).
 * {@link TaskEntity} is the source of truth for each task and keeps this list in step. Adding and removing
 * are idempotent, so the task entity can repeat them after recovery.
 */
public final class TaskInboxEntity extends EventSourcedBehavior<TaskInboxEntity.Command, TaskInboxEntity.Event, TaskInboxEntity.State> {

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "durable-agents-inbox");

    public sealed interface Command extends JsonSerializable {}

    public record Add(HumanTask task) implements Command {}

    public record Remove(String taskId) implements Command {}

    public record List_(ActorRef<OpenTasks> replyTo) implements Command {}

    public record OpenTasks(List<HumanTask> tasks) implements JsonSerializable {}

    public sealed interface Event extends JsonSerializable {}

    public record TaskAdded(HumanTask task) implements Event {}

    public record TaskRemoved(String taskId) implements Event {}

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
                .onCommand(Add.class, (s, c) -> c.task().equals(s.open().get(c.task().taskId()))
                        ? Effect().none()
                        : Effect().persist(new TaskAdded(c.task())))
                .onCommand(Remove.class, (s, c) -> s.open().containsKey(c.taskId())
                        ? Effect().persist(new TaskRemoved(c.taskId()))
                        : Effect().none())
                .onCommand(List_.class, (s, c) -> {
                    c.replyTo().tell(new OpenTasks(new ArrayList<>(s.open().values())));
                    return Effect().none();
                })
                .build();
    }

    @Override
    public EventHandler<State, Event> eventHandler() {
        return newEventHandlerBuilder().forAnyState()
                .onEvent(TaskAdded.class, (s, e) -> s.with(e.task()))
                .onEvent(TaskRemoved.class, (s, e) -> s.without(e.taskId()))
                .build();
    }

    @Override
    public RetentionCriteria retentionCriteria() {
        return RetentionCriteria.snapshotEvery(200, 2);
    }
}
