package com.provenmap.durableagents.participant.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.expr.ExpressionEngine;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.participant.AssignmentPolicy;
import com.provenmap.durableagents.participant.Capability;
import com.provenmap.durableagents.participant.ParticipantId;
import com.provenmap.durableagents.participant.Presence;
import com.provenmap.durableagents.participant.Registration;
import org.apache.pekko.cluster.sharding.typed.javadsl.ClusterSharding;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Chooses who takes a task: active participants with the capability, of an allowed kind, present, not excluded,
 * and for whom the node's {@code when} holds; then the one with the fewest open tasks, ties broken by id,
 * so the same directory state always gives the same choice.
 */
public final class Assigner {

    /** The chosen participant (null if no one qualifies) and a short reason for the record. */
    public record Choice(ParticipantId participant, String reason) {}

    private final ClusterSharding sharding;
    private final PresenceStore presence;
    private final ExpressionEngine expressions;
    private final AssignmentPolicy policy;
    private final Duration timeout;
    /** Participants that get no new tasks, such as robots an operator paused. */
    public volatile java.util.function.Predicate<ParticipantId> paused = id -> false;

    public Assigner(ClusterSharding sharding, PresenceStore presence, ExpressionEngine expressions,
                    AssignmentPolicy policy, Duration timeout) {
        this.sharding = sharding;
        this.presence = presence;
        this.expressions = expressions;
        this.policy = policy;
        this.timeout = timeout;
    }

    public CompletionStage<Choice> choose(String workflowId, String nodeId, String capability, List<String> kinds,
                                          String when, JsonNode input, Collection<String> excluded) {
        Set<ParticipantId.Kind> allowed = EnumSet.noneOf(ParticipantId.Kind.class);
        if (kinds == null || kinds.isEmpty()) allowed.add(ParticipantId.Kind.PERSON);
        else for (String k : kinds) allowed.add(ParticipantId.Kind.of(k));
        Set<ParticipantId.Kind> byPolicy = policy.allowedKinds(workflowId, nodeId, input);
        allowed.retainAll(byPolicy == null ? Set.of() : byPolicy);
        if (allowed.isEmpty()) {
            return CompletableFuture.completedFuture(new Choice(null, "the assignment policy allows none of " + kinds));
        }
        List<CompletableFuture<DirectoryEntity.Found>> asks = new ArrayList<>();
        for (ParticipantId.Kind k : allowed) {
            asks.add(sharding.entityRefFor(DirectoryEntity.TYPE_KEY, k.word())
                    .<DirectoryEntity.Found>ask(r -> new DirectoryEntity.Find(capability, r), timeout).toCompletableFuture());
        }
        return CompletableFuture.allOf(asks.toArray(CompletableFuture[]::new)).thenApply(v -> {
            List<Registration> all = new ArrayList<>();
            for (CompletableFuture<DirectoryEntity.Found> f : asks) all.addAll(f.join().registrations());
            return pick(all, capability, when, input, excluded, allowed);
        });
    }

    Choice pick(List<Registration> candidates, String capability, String when, JsonNode input,
                Collection<String> excluded, Set<ParticipantId.Kind> allowed) {
        List<Registration> ok = new ArrayList<>();
        int away = 0, declined = 0, limited = 0;
        for (Registration r : candidates) {
            ParticipantId id = r.id();
            if (excluded != null && excluded.contains(id.toString())) {
                declined++;
                continue;
            }
            if (paused.test(id) || (id.kind() != ParticipantId.Kind.AGENT && presence.known(id)
                    && presence.get(id).state() != Presence.State.AVAILABLE)) {
                away++;
                continue;
            }
            if (when != null && !when.isBlank()) {
                Capability c = r.capability(capability);
                ObjectNode ctx = Json.object();
                ctx.set("input", input == null ? Json.object() : input);
                ctx.set("limits", c == null || c.limits() == null ? Json.object() : c.limits());
                ctx.set("participant", Json.object().put("id", id.toString()).put("kind", id.kind().word())
                        .put("location", r.location()));
                boolean pass;
                try {
                    pass = expressions.evaluateBoolean(when, ctx);
                } catch (RuntimeException e) {
                    pass = false;
                }
                if (!pass) {
                    limited++;
                    continue;
                }
            }
            ok.add(r);
        }
        if (ok.isEmpty()) {
            return new Choice(null, "no " + kindsText(allowed) + " with " + capability + " can take it ("
                    + candidates.size() + " registered, " + away + " away, " + declined + " declined, " + limited
                    + " outside their limits)");
        }
        ok.sort(Comparator.<Registration>comparingLong(r -> presence.workload(r.id())).thenComparing(r -> r.id().toString()));
        Registration chosen = ok.get(0);
        return new Choice(chosen.id(), "least loaded of " + ok.size() + " with " + capability + " ("
                + presence.workload(chosen.id()) + " open)");
    }

    private static String kindsText(Set<ParticipantId.Kind> kinds) {
        List<String> words = new ArrayList<>();
        for (ParticipantId.Kind k : kinds) words.add(k.word());
        return String.join(" or ", words);
    }
}
