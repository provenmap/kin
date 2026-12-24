package com.provenmap.durableagents.inbox;

import com.provenmap.durableagents.internal.JsonSerializable;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityTypeKey;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.persistence.typed.javadsl.CommandHandler;
import org.apache.pekko.persistence.typed.javadsl.EventHandler;
import org.apache.pekko.persistence.typed.javadsl.EventSourcedBehavior;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * The ids of every inbox that has ever held a task, so {@code Tasks.pending(null)} can ask each one.
 * Written once per new inbox, not once per task.
 */
public final class InboxIndexEntity extends EventSourcedBehavior<InboxIndexEntity.Command, InboxIndexEntity.Event, InboxIndexEntity.State> {

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "durable-agents-inbox-index");
    public static final String ENTITY_ID = "all";

    public sealed interface Command extends JsonSerializable {}

    public record Register(String inboxId) implements Command {}

    public record List_(ActorRef<InboxIds> replyTo) implements Command {}

    public record InboxIds(List<String> ids) implements JsonSerializable {}

    public sealed interface Event extends JsonSerializable {}

    public record InboxRegistered(String inboxId) implements Event {}

    public record State(Set<String> ids) implements JsonSerializable {
        public State {
            ids = ids == null ? new TreeSet<>() : ids;
        }
    }

    public static Behavior<Command> create(String entityId) {
        return new InboxIndexEntity(PersistenceId.ofUniqueId(TYPE_KEY.name() + "|" + entityId));
    }

    private InboxIndexEntity(PersistenceId id) {
        super(id);
    }

    @Override
    public State emptyState() {
        return new State(new TreeSet<>());
    }

    @Override
    public CommandHandler<Command, Event, State> commandHandler() {
        return newCommandHandlerBuilder().forAnyState()
                .onCommand(Register.class, (s, c) -> s.ids().contains(c.inboxId())
                        ? Effect().none()
                        : Effect().persist(new InboxRegistered(c.inboxId())))
                .onCommand(List_.class, (s, c) -> {
                    c.replyTo().tell(new InboxIds(new ArrayList<>(s.ids())));
                    return Effect().none();
                })
                .build();
    }

    @Override
    public EventHandler<State, Event> eventHandler() {
        return newEventHandlerBuilder().forAnyState()
                .onEvent(InboxRegistered.class, (s, e) -> {
                    Set<String> ids = new TreeSet<>(s.ids());
                    ids.add(e.inboxId());
                    return new State(ids);
                })
                .build();
    }
}
