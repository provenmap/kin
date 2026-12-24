package com.provenmap.durableagents.participant.internal;

import com.provenmap.durableagents.internal.JsonSerializable;
import com.provenmap.durableagents.participant.ParticipantId;
import com.provenmap.durableagents.participant.Registration;
import org.apache.pekko.Done;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityTypeKey;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.persistence.typed.javadsl.CommandHandler;
import org.apache.pekko.persistence.typed.javadsl.EventHandler;
import org.apache.pekko.persistence.typed.javadsl.EventSourcedBehavior;
import org.apache.pekko.persistence.typed.javadsl.RetentionCriteria;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The registrations of one kind of participant (entity id {@code person}, {@code agent} or {@code robot}).
 * Registering the same registration again does nothing, so every node can register its agents at startup.
 */
public final class DirectoryEntity extends EventSourcedBehavior<DirectoryEntity.Command, DirectoryEntity.Event, DirectoryEntity.State> {

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "durable-agents-directory");

    public sealed interface Command extends JsonSerializable {}

    public record Register(Registration registration, ActorRef<Done> replyTo) implements Command {}

    public record Retire(ParticipantId id, ActorRef<Done> replyTo) implements Command {}

    /** Active registrations with the capability, or all active ones when {@code capability} is null. */
    public record Find(String capability, ActorRef<Found> replyTo) implements Command {}

    public record Get(ParticipantId id, ActorRef<Found> replyTo) implements Command {}

    public record Found(List<Registration> registrations) implements JsonSerializable {}

    public sealed interface Event extends JsonSerializable {}

    public record Registered(Registration registration) implements Event {}

    public record Retired(ParticipantId id) implements Event {}

    public record State(Map<String, Registration> byId) implements JsonSerializable {
        public State {
            byId = byId == null ? new TreeMap<>() : byId;
        }

        State with(Registration r) {
            Map<String, Registration> m = new TreeMap<>(byId);
            m.put(r.id().toString(), r);
            return new State(m);
        }
    }

    public static Behavior<Command> create(String entityId) {
        return new DirectoryEntity(PersistenceId.ofUniqueId(TYPE_KEY.name() + "|" + entityId));
    }

    private DirectoryEntity(PersistenceId id) {
        super(id);
    }

    @Override
    public State emptyState() {
        return new State(new TreeMap<>());
    }

    @Override
    public CommandHandler<Command, Event, State> commandHandler() {
        return newCommandHandlerBuilder().forAnyState()
                .onCommand(Register.class, (s, c) -> {
                    Registration existing = s.byId().get(c.registration().id().toString());
                    if (c.registration().equals(existing)) return Effect().reply(c.replyTo(), Done.getInstance());
                    return Effect().persist(new Registered(c.registration())).thenReply(c.replyTo(), ns -> Done.getInstance());
                })
                .onCommand(Retire.class, (s, c) -> {
                    Registration existing = s.byId().get(c.id().toString());
                    if (existing == null || !existing.active()) return Effect().reply(c.replyTo(), Done.getInstance());
                    return Effect().persist(new Retired(c.id())).thenReply(c.replyTo(), ns -> Done.getInstance());
                })
                .onCommand(Find.class, (s, c) -> {
                    List<Registration> out = new ArrayList<>();
                    for (Registration r : s.byId().values()) {
                        if (r.active() && (c.capability() == null || r.can(c.capability()))) out.add(r);
                    }
                    c.replyTo().tell(new Found(out));
                    return Effect().none();
                })
                .onCommand(Get.class, (s, c) -> {
                    Registration r = s.byId().get(c.id().toString());
                    c.replyTo().tell(new Found(r == null ? List.of() : List.of(r)));
                    return Effect().none();
                })
                .build();
    }

    @Override
    public EventHandler<State, Event> eventHandler() {
        return newEventHandlerBuilder().forAnyState()
                .onEvent(Registered.class, (s, e) -> s.with(e.registration()))
                .onEvent(Retired.class, (s, e) -> s.with(s.byId().get(e.id().toString()).retired()))
                .build();
    }

    @Override
    public RetentionCriteria retentionCriteria() {
        return RetentionCriteria.snapshotEvery(100, 2);
    }
}
