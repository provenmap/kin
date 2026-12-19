package io.durableagents.governance.internal;

import io.durableagents.activity.ActivityFeed;
import io.durableagents.governance.Policy;
import io.durableagents.governance.PolicyChange;
import io.durableagents.governance.PolicyVersion;
import io.durableagents.internal.JsonSerializable;
import io.durableagents.json.Json;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.cluster.sharding.typed.javadsl.EntityTypeKey;
import org.apache.pekko.persistence.typed.PersistenceId;
import org.apache.pekko.persistence.typed.RecoveryCompleted;
import org.apache.pekko.persistence.typed.javadsl.CommandHandler;
import org.apache.pekko.persistence.typed.javadsl.EventHandler;
import org.apache.pekko.persistence.typed.javadsl.EventSourcedBehavior;
import org.apache.pekko.persistence.typed.javadsl.RetentionCriteria;
import org.apache.pekko.persistence.typed.javadsl.SignalHandler;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The cluster's one policy, with every version since the first. Each change is checked against the version the
 * person saw, so two people editing at once can't overwrite each other. Every node's {@link PolicyCache} gets the
 * new policy as soon as it is stored.
 */
public final class PolicyEntity extends EventSourcedBehavior<PolicyEntity.Command, PolicyEntity.Event, PolicyEntity.State> {

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "durable-agents-policy");
    public static final String ID = "policy";

    public sealed interface Command extends JsonSerializable {}

    /** @param expectedVersion the version the change was made against; -1 for whatever is current */
    public record Change(List<PolicyChange> changes, long expectedVersion, String by, String reason,
                         ActorRef<Result> replyTo) implements Command {}

    public record Revert(long toVersion, long expectedVersion, String by, String reason, ActorRef<Result> replyTo)
            implements Command {}

    public record Get(ActorRef<Policy> replyTo) implements Command {}

    public record GetHistory(int limit, ActorRef<History> replyTo) implements Command {}

    public record Result(boolean accepted, String message, Policy policy, List<String> diff) implements JsonSerializable {}

    public record History(List<PolicyVersion> versions) implements JsonSerializable {}

    public sealed interface Event extends JsonSerializable {}

    public record PolicyChanged(PolicyVersion version) implements Event {}

    public record State(Policy current, List<PolicyVersion> versions) implements JsonSerializable {}

    private final Consumer<Policy> publish;
    private final ActivityFeed activity;

    public static Behavior<Command> create(Consumer<Policy> publish, ActivityFeed activity) {
        return Behaviors.setup(ctx -> new PolicyEntity(publish, activity));
    }

    private PolicyEntity(Consumer<Policy> publish, ActivityFeed activity) {
        super(PersistenceId.ofUniqueId(TYPE_KEY.name() + "|" + ID));
        this.publish = publish;
        this.activity = activity;
    }

    @Override
    public State emptyState() {
        return new State(Policy.empty(), List.of());
    }

    @Override
    public RetentionCriteria retentionCriteria() {
        return RetentionCriteria.snapshotEvery(100, 2);
    }

    @Override
    public CommandHandler<Command, Event, State> commandHandler() {
        return newCommandHandlerBuilder().forAnyState()
                .onCommand(Change.class, (s, c) -> {
                    String stale = stale(s, c.expectedVersion());
                    if (stale != null) return Effect().reply(c.replyTo(), new Result(false, stale, s.current(), List.of()));
                    Policy next = s.current();
                    try {
                        for (PolicyChange ch : c.changes()) next = ch.apply(next);
                    } catch (RuntimeException e) {
                        return Effect().reply(c.replyTo(), new Result(false, e.getMessage(), s.current(), List.of()));
                    }
                    return store(s, next, c.changes(), null, c.by(), c.reason(), c.replyTo());
                })
                .onCommand(Revert.class, (s, c) -> {
                    String stale = stale(s, c.expectedVersion());
                    if (stale != null) return Effect().reply(c.replyTo(), new Result(false, stale, s.current(), List.of()));
                    Policy target = c.toVersion() == 0 ? Policy.empty() : s.versions().stream()
                            .filter(v -> v.version() == c.toVersion()).map(PolicyVersion::policy).findFirst().orElse(null);
                    if (target == null) {
                        return Effect().reply(c.replyTo(), new Result(false, "There is no policy version " + c.toVersion(),
                                s.current(), List.of()));
                    }
                    return store(s, target, List.of(), c.toVersion(), c.by(), c.reason(), c.replyTo());
                })
                .onCommand(Get.class, (s, c) -> Effect().reply(c.replyTo(), s.current()))
                .onCommand(GetHistory.class, (s, c) -> {
                    List<PolicyVersion> v = s.versions();
                    int from = Math.max(0, v.size() - Math.max(1, c.limit()));
                    List<PolicyVersion> out = new ArrayList<>(v.subList(from, v.size()));
                    java.util.Collections.reverse(out);
                    return Effect().reply(c.replyTo(), new History(out));
                })
                .build();
    }

    private static String stale(State s, long expected) {
        return expected >= 0 && expected != s.current().version()
                ? "The policy changed since version " + expected + "; it is now at version " + s.current().version()
                : null;
    }

    private org.apache.pekko.persistence.typed.javadsl.ReplyEffect<Event, State> store(State s, Policy target,
            List<PolicyChange> changes, Long revertedTo, String by, String reason, ActorRef<Result> replyTo) {
        long v = s.current().version() + 1;
        Policy next = target.withVersion(v);
        List<String> diff = Policy.diff(s.current(), next);
        if (diff.isEmpty()) {
            return Effect().reply(replyTo, new Result(true, "Nothing changed", s.current(), List.of()));
        }
        PolicyVersion pv = new PolicyVersion(v, changes, revertedTo, diff, by, reason, Instant.now(), next);
        return Effect().persist(new PolicyChanged(pv)).thenRun(ns -> {
            publish.accept(ns.current());
            activity.publish("policy", ID, "PolicyChanged", Json.object().put("version", v).put("by", by)
                    .put("reason", reason).put("changes", String.join("; ", diff)));
        }).thenReply(replyTo, ns -> new Result(true, null, ns.current(), diff));
    }

    @Override
    public EventHandler<State, Event> eventHandler() {
        return newEventHandlerBuilder().forAnyState()
                .onEvent(PolicyChanged.class, (s, e) -> {
                    List<PolicyVersion> v = new ArrayList<>(s.versions());
                    v.add(e.version());
                    return new State(e.version().policy(), v);
                })
                .build();
    }

    @Override
    public SignalHandler<State> signalHandler() {
        return newSignalHandlerBuilder()
                .onSignal(RecoveryCompleted.instance(), s -> publish.accept(s.current()))
                .build();
    }
}
