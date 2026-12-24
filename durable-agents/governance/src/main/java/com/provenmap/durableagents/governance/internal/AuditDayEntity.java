package com.provenmap.durableagents.governance.internal;

import com.provenmap.durableagents.governance.AuditEntry;
import com.provenmap.durableagents.internal.JsonSerializable;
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

/** The audit entries of one day (UTC). The entity id is the date, such as {@code 2026-12-19}. */
public final class AuditDayEntity extends EventSourcedBehavior<AuditDayEntity.Command, AuditDayEntity.Recorded, AuditDayEntity.State> {

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "durable-agents-audit");

    public sealed interface Command extends JsonSerializable {}

    public record Record(AuditEntry entry, ActorRef<Done> replyTo) implements Command {}

    public record Get(ActorRef<Entries> replyTo) implements Command {}

    public record Entries(List<AuditEntry> entries) implements JsonSerializable {}

    public record Recorded(AuditEntry entry) implements JsonSerializable {}

    public record State(List<AuditEntry> entries) implements JsonSerializable {}

    public static Behavior<Command> create(String day) {
        return new AuditDayEntity(day);
    }

    private AuditDayEntity(String day) {
        super(PersistenceId.ofUniqueId(TYPE_KEY.name() + "|" + day));
    }

    @Override
    public State emptyState() {
        return new State(List.of());
    }

    @Override
    public RetentionCriteria retentionCriteria() {
        return RetentionCriteria.snapshotEvery(200, 2);
    }

    @Override
    public CommandHandler<Command, Recorded, State> commandHandler() {
        return newCommandHandlerBuilder().forAnyState()
                .onCommand(Record.class, (s, c) -> s.entries().stream().anyMatch(e -> e.id().equals(c.entry().id()))
                        ? Effect().reply(c.replyTo(), Done.getInstance())
                        : Effect().persist(new Recorded(c.entry())).thenReply(c.replyTo(), ns -> Done.getInstance()))
                .onCommand(Get.class, (s, c) -> Effect().reply(c.replyTo(), new Entries(s.entries())))
                .build();
    }

    @Override
    public EventHandler<State, Recorded> eventHandler() {
        return newEventHandlerBuilder().forAnyState()
                .onEvent(Recorded.class, (s, e) -> {
                    List<AuditEntry> l = new ArrayList<>(s.entries());
                    l.add(e.entry());
                    return new State(l);
                })
                .build();
    }
}
