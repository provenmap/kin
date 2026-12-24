package com.provenmap.durableagents.trigger.internal;

import com.provenmap.durableagents.internal.JsonSerializable;
import com.provenmap.durableagents.internal.Services;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.trigger.Cron;
import com.provenmap.durableagents.trigger.Trigger;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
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
import org.apache.pekko.persistence.typed.javadsl.RetentionCriteria;
import org.apache.pekko.persistence.typed.javadsl.SignalHandler;

import java.time.Duration;
import java.time.Instant;

/**
 * One schedule trigger (entity id = trigger name). It persists each run's scheduled time before starting it,
 * and waits for the next on a Pekko timer. A run's instance id is {@code <name>|<scheduled time>}, so a restart
 * between persisting and starting starts the same instance, never a second one.
 */
public final class ScheduleEntity extends EventSourcedBehavior<ScheduleEntity.Command, ScheduleEntity.Event, ScheduleEntity.State> {

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "durable-agents-schedule");

    public sealed interface Command extends JsonSerializable {}

    public record Wake() implements Command {}

    public record Tick(Instant slot) implements Command {}

    public record Get(ActorRef<State> replyTo) implements Command {}

    public sealed interface Event extends JsonSerializable {}

    public record RunFired(Instant slot, Instant at) implements Event {}

    /** Runs that came due while the cluster was down and were not run (missed-run policy SKIP). */
    public record RunsSkipped(Instant upTo, Instant at) implements Event {}

    /** @param next when the next run is due, as last computed (not persisted, for display) */
    public record State(Instant lastSlot, int runs, int skipped, Instant next) implements JsonSerializable {}

    private final String name;
    private final Services svc;
    private final ActorContext<Command> ctx;
    private final TimerScheduler<Command> timers;
    private Instant nextDue;

    public static Behavior<Command> create(String name, Services svc) {
        return Behaviors.setup(ctx -> Behaviors.withTimers(timers -> new ScheduleEntity(name, svc, ctx, timers)));
    }

    private ScheduleEntity(String name, Services svc, ActorContext<Command> ctx, TimerScheduler<Command> timers) {
        super(PersistenceId.ofUniqueId(TYPE_KEY.name() + "|" + name));
        this.name = name;
        this.svc = svc;
        this.ctx = ctx;
        this.timers = timers;
    }

    private Trigger trigger() {
        return svc.triggers.get(name);
    }

    @Override
    public State emptyState() {
        return new State(null, 0, 0, null);
    }

    @Override
    public RetentionCriteria retentionCriteria() {
        return RetentionCriteria.snapshotEvery(100, 2);
    }

    @Override
    public SignalHandler<State> signalHandler() {
        return newSignalHandlerBuilder().onSignal(RecoveryCompleted.instance(), s -> ctx.getSelf().tell(new Wake())).build();
    }

    @Override
    public CommandHandler<Command, Event, State> commandHandler() {
        return newCommandHandlerBuilder().forAnyState()
                .onCommand(Wake.class, this::plan)
                .onCommand(Tick.class, (s, c) -> {
                    if (s.lastSlot() != null && !c.slot().isAfter(s.lastSlot())) return plan(s, new Wake());
                    return fire(c.slot());
                })
                .onCommand(Get.class, (s, c) -> {
                    c.replyTo().tell(new State(s.lastSlot(), s.runs(), s.skipped(), nextDue));
                    return Effect().none();
                })
                .build();
    }

    /** Works out the next run: fires or skips any that were missed, then sets a timer for the next. */
    private Effect<Event, State> plan(State s, Wake w) {
        Trigger t = trigger();
        if (t == null) {
            ctx.getLog().warn("Schedule {} has no trigger on this node; it does nothing", name);
            return Effect().none();
        }
        Instant now = svc.clock.instant();
        if (s.lastSlot() != null) {
            Instant due = nextAfter(t, s.lastSlot());
            if (!due.isAfter(now)) {
                Instant latest = due;
                for (Instant n = nextAfter(t, latest); !n.isAfter(now); n = nextAfter(t, n)) latest = n;
                if (t.missedRuns() == Trigger.MissedRuns.RUN_ONCE) return fire(latest);
                Instant upTo = latest;
                return Effect().persist(new RunsSkipped(upTo, now)).thenRun(ns -> {
                    svc.activity.publish("trigger", name, "RunsSkipped", Json.object().put("upTo", upTo.toString()));
                    arm(t, ns);
                });
            }
        }
        arm(t, s);
        return Effect().none();
    }

    private Effect<Event, State> fire(Instant slot) {
        Trigger t = trigger();
        return Effect().persist(new RunFired(slot, svc.clock.instant())).thenRun(ns -> {
            svc.triggers.onSchedule(t, slot);
            arm(t, ns);
        });
    }

    private void arm(Trigger t, State s) {
        Instant now = svc.clock.instant();
        Instant from = s.lastSlot() == null || s.lastSlot().isBefore(now) ? now : s.lastSlot();
        nextDue = nextAfter(t, from);
        long ms = Math.max(1, Duration.between(now, nextDue).toMillis());
        timers.startSingleTimer("tick", new Tick(nextDue), Duration.ofMillis(ms));
    }

    /** The first scheduled time strictly after {@code t}: aligned to the epoch for intervals, UTC for cron. */
    static Instant nextAfter(Trigger trigger, Instant t) {
        if (trigger.cron() != null) return Cron.parse(trigger.cron()).next(t);
        long every = trigger.every().toMillis();
        long ms = t.toEpochMilli();
        return Instant.ofEpochMilli((Math.floorDiv(ms, every) + 1) * every);
    }

    @Override
    public EventHandler<State, Event> eventHandler() {
        return newEventHandlerBuilder().forAnyState()
                .onEvent(RunFired.class, (s, e) -> new State(e.slot(), s.runs() + 1, s.skipped(), null))
                .onEvent(RunsSkipped.class, (s, e) -> new State(e.upTo(), s.runs(), s.skipped() + 1, null))
                .build();
    }
}
