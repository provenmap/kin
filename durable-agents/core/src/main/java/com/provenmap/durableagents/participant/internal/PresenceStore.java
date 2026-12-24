package com.provenmap.durableagents.participant.internal;

import com.provenmap.durableagents.participant.ParticipantId;
import com.provenmap.durableagents.participant.Presence;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.Props;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.cluster.ddata.Key;
import org.apache.pekko.cluster.ddata.LWWMap;
import org.apache.pekko.cluster.ddata.LWWMapKey;
import org.apache.pekko.cluster.ddata.PNCounterMap;
import org.apache.pekko.cluster.ddata.PNCounterMapKey;
import org.apache.pekko.cluster.ddata.SelfUniqueAddress;
import org.apache.pekko.cluster.ddata.typed.javadsl.DistributedData;
import org.apache.pekko.cluster.ddata.typed.javadsl.Replicator;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Presence and open-task counts of every participant, in Pekko Distributed Data. Never journaled:
 * the data is replicated to every node by gossip, survives the loss of a node, and is reported again by
 * the participants after a full restart. Reads are local and do not wait.
 */
public final class PresenceStore {

    static final Key<LWWMap<String, Presence>> PRESENCE = LWWMapKey.create("durable-agents-presence");
    static final Key<PNCounterMap<String>> WORKLOAD = PNCounterMapKey.create("durable-agents-workload");

    private final ActorRef<Replicator.Command> replicator;
    private final SelfUniqueAddress self;
    private final ActorRef<Replicator.UpdateResponse<LWWMap<String, Presence>>> presenceAcks;
    private final ActorRef<Replicator.UpdateResponse<PNCounterMap<String>>> workloadAcks;
    private final AtomicReference<Map<String, Presence>> presence = new AtomicReference<>(Map.of());
    private final AtomicReference<Map<String, Long>> workload = new AtomicReference<>(Map.of());

    public PresenceStore(ActorSystem<?> system) {
        DistributedData dd = DistributedData.get(system);
        this.replicator = dd.replicator();
        this.self = dd.selfUniqueAddress();
        this.presenceAcks = system.ignoreRef();
        this.workloadAcks = system.ignoreRef();
        system.systemActorOf(subscriber(), "durable-agents-presence", Props.empty());
    }

    private Behavior<Object> subscriber() {
        return Behaviors.setup(ctx -> {
            ActorRef<Object> me = ctx.getSelf();
            replicator.tell(new Replicator.Subscribe<>(PRESENCE, me.<Replicator.SubscribeResponse<LWWMap<String, Presence>>>narrow()));
            replicator.tell(new Replicator.Subscribe<>(WORKLOAD, me.<Replicator.SubscribeResponse<PNCounterMap<String>>>narrow()));
            return Behaviors.receive(Object.class)
                    .onMessage(Replicator.Changed.class, ch -> {
                        if (ch.key().equals(PRESENCE)) {
                            @SuppressWarnings("unchecked")
                            LWWMap<String, Presence> m = (LWWMap<String, Presence>) ch.dataValue();
                            presence.set(Map.copyOf(m.getEntries()));
                        } else if (ch.key().equals(WORKLOAD)) {
                            @SuppressWarnings("unchecked")
                            PNCounterMap<String> m = (PNCounterMap<String>) ch.dataValue();
                            Map<String, Long> out = new HashMap<>();
                            for (Map.Entry<String, BigInteger> e : m.getEntries().entrySet()) out.put(e.getKey(), e.getValue().longValue());
                            workload.set(Map.copyOf(out));
                        }
                        return Behaviors.same();
                    })
                    .build();
        });
    }

    public void set(ParticipantId id, Presence p) {
        String key = id.toString();
        Map<String, Presence> local = new HashMap<>(presence.get());
        local.put(key, p);
        presence.set(Map.copyOf(local));
        replicator.tell(new Replicator.Update<>(PRESENCE, LWWMap.create(), Replicator.writeLocal(), presenceAcks,
                m -> m.put(self, key, p)));
    }

    public Presence get(ParticipantId id) {
        return presence.get().getOrDefault(id.toString(), Presence.unknown());
    }

    /** Whether anyone has reported presence for this participant. Agents never do and count as available. */
    public boolean known(ParticipantId id) {
        return presence.get().containsKey(id.toString());
    }

    public Map<String, Presence> all() {
        return presence.get();
    }

    /** Changes a participant's open-task count by {@code delta}. */
    public void addWork(ParticipantId id, long delta) {
        String key = id.toString();
        Map<String, Long> local = new HashMap<>(workload.get());
        local.merge(key, delta, Long::sum);
        workload.set(Map.copyOf(local));
        replicator.tell(new Replicator.Update<>(WORKLOAD, PNCounterMap.create(), Replicator.writeLocal(), workloadAcks,
                m -> delta >= 0 ? m.increment(self, key, delta) : m.decrement(self, key, -delta)));
    }

    public long workload(ParticipantId id) {
        return Math.max(0, workload.get().getOrDefault(id.toString(), 0L));
    }
}
