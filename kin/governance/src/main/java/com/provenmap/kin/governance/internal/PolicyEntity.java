package com.provenmap.kin.governance.internal;

import com.provenmap.kin.activity.ActivityFeed;
import com.provenmap.kin.governance.Policy;
import com.provenmap.kin.governance.PolicyChange;
import com.provenmap.kin.governance.PolicyVersion;
import com.provenmap.kin.internal.JsonSerializable;
import com.provenmap.kin.json.Json;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.javadsl.TimerScheduler;
import com.provenmap.kin.governance.PolicyProposal;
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

    public static final EntityTypeKey<Command> TYPE_KEY = EntityTypeKey.create(Command.class, "kin-policy");
    public static final String ID = "policy";

    public sealed interface Command extends JsonSerializable {}

    /** @param expectedVersion the version the change was made against; -1 for whatever is current */
    public record Change(List<PolicyChange> changes, long expectedVersion, String by, String reason,
                         ActorRef<Result> replyTo) implements Command {}

    public record Revert(long toVersion, long expectedVersion, String by, String reason, ActorRef<Result> replyTo)
            implements Command {}

    public record Get(ActorRef<Policy> replyTo) implements Command {}

    /** The policy in force and an earlier version of it, for working out what going back would change. */
    public record GetVersion(long version, ActorRef<Versions> replyTo) implements Command {}

    /** @param earlier null when there is no such version */
    public record Versions(Policy current, Policy earlier) implements JsonSerializable {}

    public record GetHistory(int limit, ActorRef<History> replyTo) implements Command {}

    /** A change that waits for a second person's review, a time, or both. With neither it applies at once. */
    public record Propose(String id, List<PolicyChange> changes, long expectedVersion, String by, String reason,
                          Instant applyAt, boolean needsReview, ActorRef<ProposalReply> replyTo) implements Command {}

    /** A second person approves or rejects a proposal. The proposer cannot. */
    public record Review(String id, String by, boolean approve, String note, ActorRef<ProposalReply> replyTo)
            implements Command {}

    /** The proposer, or a policy admin, takes back a proposal that has not been applied. */
    public record Withdraw(String id, String by, String note, ActorRef<ProposalReply> replyTo) implements Command {}

    public record GetProposals(ActorRef<Proposals> replyTo) implements Command {}

    /** From the timer: a scheduled proposal's time has come. */
    public record ApplyDue(String id) implements Command {}

    public record ProposalReply(boolean accepted, String message, PolicyProposal proposal) implements JsonSerializable {}

    public record Proposals(List<PolicyProposal> proposals) implements JsonSerializable {}

    public record Result(boolean accepted, String message, Policy policy, List<String> diff) implements JsonSerializable {}

    public record History(List<PolicyVersion> versions) implements JsonSerializable {}

    public sealed interface Event extends JsonSerializable {}

    public record PolicyChanged(PolicyVersion version) implements Event {}

    /** A proposal was made or changed state; the newest copy replaces the older one. */
    public record ProposalSaved(PolicyProposal proposal) implements Event {}

    public record State(Policy current, List<PolicyVersion> versions, List<PolicyProposal> proposals)
            implements JsonSerializable {
        public State {
            proposals = proposals == null ? List.of() : List.copyOf(proposals);
        }

        PolicyProposal proposal(String id) {
            return proposals.stream().filter(p -> p.id().equals(id)).findFirst().orElse(null);
        }
    }

    private final Consumer<Policy> publish;
    private final ActivityFeed activity;
    private final TimerScheduler<Command> timers;

    public static Behavior<Command> create(Consumer<Policy> publish, ActivityFeed activity) {
        return Behaviors.setup(ctx -> Behaviors.withTimers(timers -> new PolicyEntity(publish, activity, timers)));
    }

    private PolicyEntity(Consumer<Policy> publish, ActivityFeed activity, TimerScheduler<Command> timers) {
        super(PersistenceId.ofUniqueId(TYPE_KEY.name() + "|" + ID));
        this.publish = publish;
        this.activity = activity;
        this.timers = timers;
    }

    @Override
    public State emptyState() {
        return new State(Policy.empty(), List.of(), List.of());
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
                    Policy target = version(s, c.toVersion());
                    if (target == null) {
                        return Effect().reply(c.replyTo(), new Result(false, "There is no policy version " + c.toVersion(),
                                s.current(), List.of()));
                    }
                    return store(s, target, List.of(), c.toVersion(), c.by(), c.reason(), c.replyTo());
                })
                .onCommand(Propose.class, this::propose)
                .onCommand(Review.class, this::review)
                .onCommand(Withdraw.class, (s, c) -> {
                    PolicyProposal p = s.proposal(c.id());
                    if (p == null || !p.open()) {
                        return Effect().reply(c.replyTo(), new ProposalReply(false, p == null ? "No proposal " + c.id()
                                : "Proposal " + c.id() + " is " + p.status().name().toLowerCase().replace('_', ' '), p));
                    }
                    PolicyProposal w = PolicyProposal.update(p, PolicyProposal.Status.WITHDRAWN, c.by(), c.note(), Instant.now(), null, null);
                    timers.cancel(c.id());
                    return Effect().persist(new ProposalSaved(w)).thenRun(ns -> said(w, "ProposalWithdrawn"))
                            .thenReply(c.replyTo(), ns -> new ProposalReply(true, "Withdrawn", w));
                })
                .onCommand(GetProposals.class, (s, c) -> Effect().reply(c.replyTo(), new Proposals(s.proposals())))
                .onCommand(ApplyDue.class, (s, c) -> {
                    PolicyProposal p = s.proposal(c.id());
                    if (p == null || p.status() != PolicyProposal.Status.SCHEDULED) return Effect().noReply();
                    if (p.applyAt() != null && p.applyAt().isAfter(Instant.now())) {
                        arm(p);
                        return Effect().noReply();
                    }
                    return applyProposal(s, p, null);
                })
                .onCommand(Get.class, (s, c) -> Effect().reply(c.replyTo(), s.current()))
                .onCommand(GetVersion.class, (s, c) -> Effect().reply(c.replyTo(),
                        new Versions(s.current(), version(s, c.version()))))
                .onCommand(GetHistory.class, (s, c) -> {
                    List<PolicyVersion> v = s.versions();
                    int from = Math.max(0, v.size() - Math.max(1, c.limit()));
                    List<PolicyVersion> out = new ArrayList<>(v.subList(from, v.size()));
                    java.util.Collections.reverse(out);
                    return Effect().reply(c.replyTo(), new History(out));
                })
                .build();
    }

    private org.apache.pekko.persistence.typed.javadsl.ReplyEffect<Event, State> propose(State s, Propose c) {
        String stale = stale(s, c.expectedVersion());
        if (stale != null) return Effect().reply(c.replyTo(), new ProposalReply(false, stale, null));
        Policy next = s.current();
        try {
            for (PolicyChange ch : c.changes()) next = ch.apply(next);
        } catch (RuntimeException e) {
            return Effect().reply(c.replyTo(), new ProposalReply(false, e.getMessage(), null));
        }
        List<String> diff = Policy.diff(s.current(), next);
        if (diff.isEmpty()) return Effect().reply(c.replyTo(), new ProposalReply(false, "Nothing would change", null));
        boolean later = c.applyAt() != null && c.applyAt().isAfter(Instant.now());
        PolicyProposal p = new PolicyProposal(c.id(), c.changes(), s.current().version(), c.by(), c.reason(), Instant.now(),
                c.applyAt(), c.needsReview(), c.needsReview() ? PolicyProposal.Status.WAITING_REVIEW : PolicyProposal.Status.SCHEDULED,
                null, null, null, null, null, diff);
        if (!c.needsReview() && !later) {
            // Nothing to wait for: record it and apply it in one go.
            return applyProposal(s, p, null, c.replyTo());
        }
        return Effect().persist(new ProposalSaved(p)).thenRun(ns -> {
            if (p.status() == PolicyProposal.Status.SCHEDULED) arm(p);
            said(p, c.needsReview() ? "ReviewRequested" : "ChangeScheduled");
        }).thenReply(c.replyTo(), ns -> new ProposalReply(true, c.needsReview()
                ? "Waiting for a second person's review" : "Scheduled for " + c.applyAt(), p));
    }

    private org.apache.pekko.persistence.typed.javadsl.ReplyEffect<Event, State> review(State s, Review c) {
        PolicyProposal p = s.proposal(c.id());
        if (p == null) return Effect().reply(c.replyTo(), new ProposalReply(false, "No proposal " + c.id(), null));
        if (p.status() != PolicyProposal.Status.WAITING_REVIEW) {
            return Effect().reply(c.replyTo(), new ProposalReply(false, "Proposal " + c.id() + " is not waiting for review", p));
        }
        if (p.by().equals(c.by())) {
            return Effect().reply(c.replyTo(), new ProposalReply(false, "A second person must review it, not " + c.by(), p));
        }
        if (!c.approve()) {
            PolicyProposal r = PolicyProposal.update(p, PolicyProposal.Status.REJECTED, c.by(), c.note(), Instant.now(), null, null);
            return Effect().persist(new ProposalSaved(r)).thenRun(ns -> said(r, "ProposalRejected"))
                    .thenReply(c.replyTo(), ns -> new ProposalReply(true, "Rejected", r));
        }
        PolicyProposal ok = PolicyProposal.update(p, PolicyProposal.Status.SCHEDULED, c.by(), c.note(), Instant.now(), null, null);
        if (p.applyAt() != null && p.applyAt().isAfter(Instant.now())) {
            return Effect().persist(new ProposalSaved(ok)).thenRun(ns -> {
                arm(ok);
                said(ok, "ChangeScheduled");
            }).thenReply(c.replyTo(), ns -> new ProposalReply(true, "Approved; it applies at " + p.applyAt(), ok));
        }
        return applyProposal(s, ok, c.by(), c.replyTo());
    }

    private org.apache.pekko.persistence.typed.javadsl.ReplyEffect<Event, State> applyProposal(State s, PolicyProposal p,
                                                                                            String reviewer) {
        return applyProposal(s, p, reviewer, null);
    }

    /** Applies a proposal to the policy in force now, as a new version; records it as applied, or failed. */
    private org.apache.pekko.persistence.typed.javadsl.ReplyEffect<Event, State> applyProposal(State s, PolicyProposal p,
            String reviewer, ActorRef<ProposalReply> replyTo) {
        Policy next = s.current();
        try {
            for (PolicyChange ch : p.changes()) next = ch.apply(next);
        } catch (RuntimeException e) {
            PolicyProposal f = PolicyProposal.update(p, PolicyProposal.Status.FAILED, null, null, null, null, e.getMessage());
            var eff = Effect().persist(new ProposalSaved(f)).thenRun(ns -> said(f, "ProposalFailed"));
            return replyTo == null ? eff.thenNoReply() : eff.thenReply(replyTo, ns -> new ProposalReply(false, e.getMessage(), f));
        }
        long v = s.current().version() + 1;
        Policy versioned = next.withVersion(v);
        List<String> diff = Policy.diff(s.current(), versioned);
        String who = reviewer != null ? reviewer : p.reviewedBy();
        if (diff.isEmpty()) {
            PolicyProposal done = PolicyProposal.update(p, PolicyProposal.Status.APPLIED, null, null, null,
                    s.current().version(), "Nothing changed: the policy already had these values");
            var eff = Effect().persist(new ProposalSaved(done)).thenRun(ns -> said(done, "ProposalApplied"));
            return replyTo == null ? eff.thenNoReply() : eff.thenReply(replyTo, ns -> new ProposalReply(true, done.message(), done));
        }
        String reason = (p.reason() == null ? "" : p.reason()) + (who != null ? " (reviewed by " + who + ")" : "")
                + (p.applyAt() != null ? " (scheduled for " + p.applyAt() + ")" : "");
        PolicyVersion pv = new PolicyVersion(v, p.changes(), null, diff, p.by(), reason.trim(), Instant.now(), versioned);
        PolicyProposal done = PolicyProposal.update(p, PolicyProposal.Status.APPLIED, null, null, null, v, null);
        var eff = Effect().persist(List.of(new PolicyChanged(pv), new ProposalSaved(done))).thenRun(ns -> {
            publish.accept(ns.current());
            activity.publish("policy", ID, "PolicyChanged", Json.object().put("version", v).put("by", p.by())
                    .put("reason", pv.reason()).put("changes", String.join("; ", diff)));
            said(done, "ProposalApplied");
        });
        return replyTo == null ? eff.thenNoReply()
                : eff.thenReply(replyTo, ns -> new ProposalReply(true, "Applied as version " + v + ": " + String.join("; ", diff), done));
    }

    private void arm(PolicyProposal p) {
        java.time.Duration d = p.applyAt() == null ? java.time.Duration.ZERO : java.time.Duration.between(Instant.now(), p.applyAt());
        // Timers cannot wait for ever; a far-off change is checked again when this one fires.
        java.time.Duration max = java.time.Duration.ofDays(20);
        timers.startSingleTimer(p.id(), new ApplyDue(p.id()), d.isNegative() ? java.time.Duration.ofMillis(1) : d.compareTo(max) > 0 ? max : d);
    }

    private void said(PolicyProposal p, String kind) {
        activity.publish("policy", "proposal:" + p.id(), kind, Json.object().put("id", p.id()).put("by", p.by())
                .put("status", p.status().name()).put("reviewedBy", p.reviewedBy())
                .put("changes", String.join("; ", p.diff())));
    }

    /** A version of the policy, 0 being the empty one; null when there is none. */
    private static Policy version(State s, long version) {
        return version == 0 ? Policy.empty() : s.versions().stream().filter(v -> v.version() == version)
                .map(PolicyVersion::policy).findFirst().orElse(null);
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
                    return new State(e.version().policy(), v, s.proposals());
                })
                .onEvent(ProposalSaved.class, (s, e) -> {
                    List<PolicyProposal> list = new ArrayList<>();
                    for (PolicyProposal p : s.proposals()) if (!p.id().equals(e.proposal().id())) list.add(p);
                    list.add(e.proposal());
                    // Keep every open proposal and the 200 most recent closed ones.
                    long closed = list.stream().filter(p -> !p.open()).count();
                    if (closed > 200) {
                        long drop = closed - 200;
                        List<PolicyProposal> kept = new ArrayList<>();
                        for (PolicyProposal p : list) {
                            if (!p.open() && drop > 0) { drop--; continue; }
                            kept.add(p);
                        }
                        list = kept;
                    }
                    return new State(s.current(), s.versions(), list);
                })
                .build();
    }

    @Override
    public SignalHandler<State> signalHandler() {
        return newSignalHandlerBuilder()
                .onSignal(RecoveryCompleted.instance(), s -> {
                    publish.accept(s.current());
                    for (PolicyProposal p : s.proposals()) if (p.status() == PolicyProposal.Status.SCHEDULED) arm(p);
                })
                .build();
    }
}
