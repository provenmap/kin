package com.provenmap.durableagents;

import com.provenmap.durableagents.internal.Services;
import com.provenmap.durableagents.participant.ParticipantId;
import com.provenmap.durableagents.participant.Presence;
import com.provenmap.durableagents.participant.Registration;
import com.provenmap.durableagents.participant.internal.DirectoryEntity;
import org.apache.pekko.Done;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Who can take work: agents, robots and people, with their capabilities and presence.
 * Registrations are journaled. Presence and open-task counts live in Distributed Data and are not.
 */
public final class Directory {

    private final Services svc;

    Directory(Services svc) {
        this.svc = svc;
    }

    /** Adds or updates a participant. Registering the same registration again does nothing. */
    public CompletionStage<Done> register(Registration registration) {
        return svc.sharding().entityRefFor(DirectoryEntity.TYPE_KEY, registration.id().kind().word())
                .ask(r -> new DirectoryEntity.Register(registration, r), svc.askTimeout);
    }

    /** Marks a participant retired. Retired participants are never chosen for work. */
    public CompletionStage<Done> retire(ParticipantId id) {
        return svc.sharding().entityRefFor(DirectoryEntity.TYPE_KEY, id.kind().word())
                .ask(r -> new DirectoryEntity.Retire(id, r), svc.askTimeout);
    }

    public CompletionStage<Optional<Registration>> get(ParticipantId id) {
        return svc.sharding().entityRefFor(DirectoryEntity.TYPE_KEY, id.kind().word())
                .<DirectoryEntity.Found>ask(r -> new DirectoryEntity.Get(id, r), svc.askTimeout)
                .thenApply(f -> f.registrations().stream().findFirst());
    }

    /**
     * Active participants of the given kinds with a capability (every active one when {@code capability} is null),
     * sorted by id.
     */
    public CompletionStage<List<Registration>> find(String capability, Collection<ParticipantId.Kind> kinds) {
        Collection<ParticipantId.Kind> ks = kinds == null || kinds.isEmpty() ? EnumSet.allOf(ParticipantId.Kind.class) : kinds;
        List<CompletableFuture<DirectoryEntity.Found>> asks = new ArrayList<>();
        for (ParticipantId.Kind k : ks) {
            asks.add(svc.sharding().entityRefFor(DirectoryEntity.TYPE_KEY, k.word())
                    .<DirectoryEntity.Found>ask(r -> new DirectoryEntity.Find(capability, r), svc.askTimeout)
                    .toCompletableFuture());
        }
        return CompletableFuture.allOf(asks.toArray(CompletableFuture[]::new)).thenApply(v -> {
            List<Registration> out = new ArrayList<>();
            for (CompletableFuture<DirectoryEntity.Found> f : asks) out.addAll(f.join().registrations());
            out.sort(Comparator.comparing(r -> r.id().toString()));
            return out;
        });
    }

    /** Last reported presence. Agents never report and are shown as available. */
    public Presence presence(ParticipantId id) {
        if (id.kind() == ParticipantId.Kind.AGENT && !svc.presence.known(id)) {
            return new Presence(Presence.State.AVAILABLE, null, null);
        }
        return svc.presence.get(id);
    }

    /** Reports a participant's presence. Not journaled. */
    public void setPresence(ParticipantId id, Presence.State state) {
        Instant now = svc.clock.instant();
        Presence old = svc.presence.get(id);
        Instant since = old.state() == state && old.since() != null ? old.since() : now;
        svc.presence.set(id, new Presence(state, since, now));
        svc.activity.publish("participant", id.toString(), "Presence",
                com.provenmap.durableagents.json.Json.object().put("state", state.name()));
        if (state == Presence.State.AWAY || state == Presence.State.OFFLINE) handBack(id);
    }

    /** A participant who goes away declines the workflow tasks offered to them, so each goes to the next candidate. */
    private void handBack(ParticipantId id) {
        Tasks tasks = new Tasks(svc);
        tasks.pendingFor(id).thenAccept(pending -> {
            for (var p : pending) {
                var t = p.task();
                if (t.kind() == com.provenmap.durableagents.inbox.HumanTask.Kind.WORKFLOW_TASK && id.equals(t.assignee())) {
                    tasks.decline(t.taskId(), id.toString(), "went " + svc.presence.get(id).state().name().toLowerCase());
                }
            }
        });
    }

    /** How many open tasks the participant holds, as last counted on this node. */
    public long workload(ParticipantId id) {
        return svc.presence.workload(id);
    }
}
