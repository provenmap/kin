package io.durableagents.agent.internal;

import io.durableagents.internal.JsonSerializable;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityTypeKey;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.persistence.typed.javadsl.CommandHandler;
import org.apache.pekko.persistence.typed.javadsl.EventHandler;
import org.apache.pekko.persistence.typed.javadsl.EventSourcedBehavior;
import org.apache.pekko.persistence.typed.javadsl.RetentionCriteria;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

/**
 * The per-day budget of one agent type: entity id {@code <agentType>|<yyyy-mm-dd>} (UTC).
 * A session reserves tokens and spend before each model call and settles the actual usage after it,
 * returning what it did not use. Reservations are idempotent by call id, so a call re-made after a
 * crash does not reserve twice.
 */
public final class BudgetEntity extends EventSourcedBehavior<BudgetEntity.Command, BudgetEntity.Event, BudgetEntity.State> {

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "durable-agents-budget");

    public sealed interface Command extends JsonSerializable {}

    public record Reserve(String callId, long tokens, BigDecimal spend, long maxTokens, BigDecimal maxSpend,
                          ActorRef<Reservation> replyTo) implements Command {}

    public record Settle(String callId, long tokens, BigDecimal spend) implements Command {}

    public record GetUsage(ActorRef<Usage> replyTo) implements Command {}

    public record Reservation(String callId, boolean granted, String reason) implements JsonSerializable {}

    public record Usage(long tokens, BigDecimal spend, long reservedTokens, BigDecimal reservedSpend)
            implements JsonSerializable {}

    public sealed interface Event extends JsonSerializable {}

    public record Reserved(String callId, long tokens, BigDecimal spend) implements Event {}

    public record Settled(String callId, long tokens, BigDecimal spend) implements Event {}

    public record Held(long tokens, BigDecimal spend) implements JsonSerializable {}

    public record State(long usedTokens, BigDecimal usedSpend, Map<String, Held> reservations)
            implements JsonSerializable {
        long reservedTokens() {
            return reservations.values().stream().mapToLong(Held::tokens).sum();
        }

        BigDecimal reservedSpend() {
            return reservations.values().stream().map(Held::spend).reduce(BigDecimal.ZERO, BigDecimal::add);
        }
    }

    public static Behavior<Command> create(String entityId) {
        return new BudgetEntity(PersistenceId.ofUniqueId(TYPE_KEY.name() + "|" + entityId));
    }

    private BudgetEntity(PersistenceId id) {
        super(id);
    }

    @Override
    public State emptyState() {
        return new State(0, BigDecimal.ZERO, new HashMap<>());
    }

    @Override
    public CommandHandler<Command, Event, State> commandHandler() {
        return newCommandHandlerBuilder().forAnyState()
                .onCommand(Reserve.class, (s, c) -> {
                    if (s.reservations().containsKey(c.callId())) {
                        c.replyTo().tell(new Reservation(c.callId(), true, null));
                        return Effect().none();
                    }
                    long tokensAfter = s.usedTokens() + s.reservedTokens() + c.tokens();
                    BigDecimal spendAfter = s.usedSpend().add(s.reservedSpend()).add(c.spend());
                    if (c.maxTokens() > 0 && tokensAfter > c.maxTokens()) {
                        c.replyTo().tell(new Reservation(c.callId(), false,
                                "Daily token budget of " + c.maxTokens() + " would be exceeded"));
                        return Effect().none();
                    }
                    if (c.maxSpend() != null && c.maxSpend().signum() > 0 && spendAfter.compareTo(c.maxSpend()) > 0) {
                        c.replyTo().tell(new Reservation(c.callId(), false,
                                "Daily spend budget of " + c.maxSpend().toPlainString() + " would be exceeded"));
                        return Effect().none();
                    }
                    return Effect().persist(new Reserved(c.callId(), c.tokens(), c.spend()))
                            .thenRun(ns -> c.replyTo().tell(new Reservation(c.callId(), true, null)));
                })
                .onCommand(Settle.class, (s, c) -> s.reservations().containsKey(c.callId())
                        ? Effect().persist(new Settled(c.callId(), c.tokens(), c.spend()))
                        : Effect().none())
                .onCommand(GetUsage.class, (s, c) -> {
                    c.replyTo().tell(new Usage(s.usedTokens(), s.usedSpend(), s.reservedTokens(), s.reservedSpend()));
                    return Effect().none();
                })
                .build();
    }

    @Override
    public EventHandler<State, Event> eventHandler() {
        return newEventHandlerBuilder().forAnyState()
                .onEvent(Reserved.class, (s, e) -> {
                    Map<String, Held> m = new HashMap<>(s.reservations());
                    m.put(e.callId(), new Held(e.tokens(), e.spend()));
                    return new State(s.usedTokens(), s.usedSpend(), m);
                })
                .onEvent(Settled.class, (s, e) -> {
                    Map<String, Held> m = new HashMap<>(s.reservations());
                    m.remove(e.callId());
                    return new State(s.usedTokens() + e.tokens(), s.usedSpend().add(e.spend()), m);
                })
                .build();
    }

    @Override
    public RetentionCriteria retentionCriteria() {
        return RetentionCriteria.snapshotEvery(100, 2);
    }
}
