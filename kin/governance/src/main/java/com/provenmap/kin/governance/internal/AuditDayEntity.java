package com.provenmap.kin.governance.internal;

import com.provenmap.kin.governance.AuditEntry;
import com.provenmap.kin.internal.JsonSerializable;
import com.provenmap.kin.json.Json;
import org.apache.pekko.Done;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityTypeKey;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.persistence.typed.javadsl.CommandHandler;
import org.apache.pekko.persistence.typed.javadsl.EventHandler;
import org.apache.pekko.persistence.typed.javadsl.EventSourcedBehavior;
import org.apache.pekko.persistence.typed.javadsl.RetentionCriteria;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** The audit entries of one day (UTC). The entity id is the date, such as {@code 2026-12-19}. */
public final class AuditDayEntity extends EventSourcedBehavior<AuditDayEntity.Command, AuditDayEntity.Recorded, AuditDayEntity.State> {

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "kin-audit");

    public sealed interface Command extends JsonSerializable {}

    public record Record(AuditEntry entry, ActorRef<Done> replyTo) implements Command {}

    /** The day's entries from position {@code from} on, as many as fit in one message. */
    public record Get(int from, ActorRef<Entries> replyTo) implements Command {}

    /** @param next where the next page starts, or null when this is the last */
    public record Entries(List<AuditEntry> entries, Integer next) implements JsonSerializable {}

    public record Recorded(AuditEntry entry) implements JsonSerializable {}

    public record State(List<AuditEntry> entries) implements JsonSerializable {}

    /**
     * The most bytes of entries in one answer, unless a single entry is larger. Pekko drops a message between nodes
     * that is over {@code pekko.remote.artery.advanced.maximum-frame-size}, 256 KiB by default.
     */
    static final int PAGE_BYTES = 100_000;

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
                .onCommand(Record.class, (s, c) -> s.entries().stream().anyMatch(e -> e.id().equals(c.entry().id())
                        && !(started(e) && !started(c.entry())))
                        ? Effect().reply(c.replyTo(), Done.getInstance())
                        : Effect().persist(new Recorded(c.entry())).thenReply(c.replyTo(), ns -> Done.getInstance()))
                .onCommand(Get.class, (s, c) -> Effect().reply(c.replyTo(), page(s.entries(), c.from())))
                .build();
    }

    private static boolean started(AuditEntry e) {
        return AuditEntry.STARTED.equals(e.outcome());
    }

    /** Positions stay the same while a reader pages: entries are only added, or replaced where they are. */
    private static Entries page(List<AuditEntry> all, int from) {
        int to = Math.max(0, from);
        int bytes = 0;
        while (to < all.size()) {
            bytes += Json.write(all.get(to)).getBytes(StandardCharsets.UTF_8).length;
            if (bytes > PAGE_BYTES && to > from) break;
            to++;
        }
        return new Entries(from >= to ? List.of() : List.copyOf(all.subList(from, to)), to < all.size() ? to : null);
    }

    @Override
    public EventHandler<State, Recorded> eventHandler() {
        return newEventHandlerBuilder().forAnyState()
                .onEvent(Recorded.class, (s, e) -> {
                    List<AuditEntry> l = new ArrayList<>(s.entries());
                    int at = -1;
                    for (int i = l.size() - 1; i >= 0 && at < 0; i--) if (l.get(i).id().equals(e.entry().id())) at = i;
                    if (at >= 0) l.set(at, e.entry());
                    else l.add(e.entry());
                    return new State(l);
                })
                .build();
    }
}
