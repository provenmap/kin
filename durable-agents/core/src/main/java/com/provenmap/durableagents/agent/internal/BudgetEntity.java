package com.provenmap.durableagents.agent.internal;

import com.provenmap.durableagents.internal.JsonSerializable;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityTypeKey;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.persistence.typed.javadsl.CommandHandler;
import org.apache.pekko.persistence.typed.javadsl.EventHandler;
import org.apache.pekko.persistence.typed.javadsl.EventSourcedBehavior;
import org.apache.pekko.persistence.typed.javadsl.RetentionCriteria;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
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

    /**
     * Reserves a call's input and as much of its reply as the day has left, up to {@code wantOut} tokens.
     * The reply granted is at least {@code minOut} tokens, or the call is refused.
     */
    public record Reserve(String callId, long inTokens, BigDecimal inSpend, long wantOut, long minOut,
                          BigDecimal outPerToken, long maxTokens, BigDecimal maxSpend,
                          ActorRef<Reservation> replyTo) implements Command {}

    public record Settle(String callId, long tokens, BigDecimal spend) implements Command {}

    public record GetUsage(ActorRef<Usage> replyTo) implements Command {}

    /**
     * @param outTokens the reply size granted; the session limits the call's reply to it
     * @param retryLater refused only because other calls hold open reservations: try again shortly
     */
    public record Reservation(String callId, boolean granted, String reason, long outTokens, boolean retryLater)
            implements JsonSerializable {}

    public record Usage(long tokens, BigDecimal spend, long reservedTokens, BigDecimal reservedSpend)
            implements JsonSerializable {}

    public sealed interface Event extends JsonSerializable {}

    public record Reserved(String callId, long tokens, BigDecimal spend, long outTokens, Instant at) implements Event {}

    public record Settled(String callId, long tokens, BigDecimal spend) implements Event {}

    public record Held(long tokens, BigDecimal spend, long outTokens, Instant at) implements JsonSerializable {
        /** A reservation whose call never settled (its session was lost) stops counting after this long. */
        boolean live(Instant now) {
            return at == null || at.isAfter(now.minus(RESERVATION_TTL));
        }
    }

    static final Duration RESERVATION_TTL = Duration.ofMinutes(15);

    public record State(long usedTokens, BigDecimal usedSpend, Map<String, Held> reservations)
            implements JsonSerializable {
        long reservedTokens() {
            Instant now = Instant.now();
            return reservations.values().stream().filter(h -> h.live(now)).mapToLong(Held::tokens).sum();
        }

        BigDecimal reservedSpend() {
            Instant now = Instant.now();
            return reservations.values().stream().filter(h -> h.live(now)).map(Held::spend).reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        boolean hasLiveReservations() {
            Instant now = Instant.now();
            return reservations.values().stream().anyMatch(h -> h.live(now));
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
                    Held held = s.reservations().get(c.callId());
                    if (held != null) {
                        c.replyTo().tell(new Reservation(c.callId(), true, null, held.outTokens(), false));
                        return Effect().none();
                    }
                    // Room left for the reply once this call's input and every open reservation are counted.
                    long tokenRoom = c.maxTokens() > 0
                            ? c.maxTokens() - s.usedTokens() - s.reservedTokens() - c.inTokens() : Long.MAX_VALUE;
                    long spendRoom = Long.MAX_VALUE;
                    if (c.maxSpend() != null && c.maxSpend().signum() > 0) {
                        BigDecimal left = c.maxSpend().subtract(s.usedSpend()).subtract(s.reservedSpend()).subtract(c.inSpend());
                        if (left.signum() < 0) spendRoom = -1;
                        else if (c.outPerToken().signum() > 0) {
                            spendRoom = left.divide(c.outPerToken(), 0, java.math.RoundingMode.FLOOR).longValue();
                        }
                    }
                    long out = Math.min(c.wantOut(), Math.min(tokenRoom, spendRoom));
                    if (out < c.minOut()) {
                        // If the room is held by calls still in flight, it may come back when they settle.
                        boolean retryLater = s.hasLiveReservations() && roomIgnoringReservations(s, c) >= c.minOut();
                        String what = tokenRoom <= spendRoom
                                ? "Daily token budget of " + c.maxTokens()
                                : "Daily spend budget of " + c.maxSpend().toPlainString();
                        c.replyTo().tell(new Reservation(c.callId(), false, what + " has no room left for this call", 0, retryLater));
                        return Effect().none();
                    }
                    final long granted = out;
                    BigDecimal spend = c.inSpend().add(c.outPerToken().multiply(BigDecimal.valueOf(granted)));
                    return Effect().persist(new Reserved(c.callId(), c.inTokens() + granted, spend, granted, Instant.now()))
                            .thenRun(ns -> c.replyTo().tell(new Reservation(c.callId(), true, null, granted, false)));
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

    /** The reply room the day would have if no other call held a reservation. */
    private static long roomIgnoringReservations(State s, Reserve c) {
        long tokenRoom = c.maxTokens() > 0 ? c.maxTokens() - s.usedTokens() - c.inTokens() : Long.MAX_VALUE;
        long spendRoom = Long.MAX_VALUE;
        if (c.maxSpend() != null && c.maxSpend().signum() > 0) {
            BigDecimal left = c.maxSpend().subtract(s.usedSpend()).subtract(c.inSpend());
            if (left.signum() < 0) spendRoom = -1;
            else if (c.outPerToken().signum() > 0) {
                spendRoom = left.divide(c.outPerToken(), 0, java.math.RoundingMode.FLOOR).longValue();
            }
        }
        return Math.min(tokenRoom, spendRoom);
    }

    @Override
    public EventHandler<State, Event> eventHandler() {
        return newEventHandlerBuilder().forAnyState()
                .onEvent(Reserved.class, (s, e) -> {
                    Map<String, Held> m = new HashMap<>(s.reservations());
                    m.put(e.callId(), new Held(e.tokens(), e.spend(), e.outTokens(), e.at()));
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
