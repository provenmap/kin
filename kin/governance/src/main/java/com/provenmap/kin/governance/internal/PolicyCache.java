package com.provenmap.kin.governance.internal;

import com.provenmap.kin.governance.Policy;
import com.provenmap.kin.internal.JsonSerializable;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.Props;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.pubsub.Topic;
import org.apache.pekko.cluster.sharding.typed.javadsl.ClusterSharding;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * This node's copy of the current policy, read on every turn and tool call without a round trip. Filled from the
 * policy entity at start-up and kept current through a cluster topic. The topic can lose a message, so the entity is
 * also asked again on a timer. An older version never replaces a newer one.
 */
public final class PolicyCache {

    public static final String TOPIC = "kin-policy";

    public record Update(Policy policy) implements JsonSerializable {}

    private volatile Policy current = Policy.empty();
    private final ActorRef<Topic.Command<Update>> topic;

    private final CompletableFuture<Void> loaded;

    /** @param loaded completed when this node first has the policy */
    public PolicyCache(ActorSystem<?> system, CompletableFuture<Void> loaded) {
        this.loaded = loaded;
        this.topic = system.systemActorOf(Topic.create(Update.class, TOPIC), "kin-policy-topic", Props.empty());
        Behavior<Update> listener = Behaviors.receiveMessage(u -> {
            put(u.policy());
            return Behaviors.same();
        });
        ActorRef<Update> ref = system.systemActorOf(listener, "kin-policy-cache", Props.empty());
        topic.tell(Topic.subscribe(ref));
    }

    /** Asks the policy entity for the current policy, again every few seconds until it answers. */
    public void load(ActorSystem<?> system, Duration timeout) {
        ask(system, timeout).whenComplete((p, err) -> {
            if (p != null) {
                put(p);
                return;
            }
            system.log().warn("Could not read the policy; no session, workflow or trigger starts on this node until it "
                    + "can. Asking again in 2 seconds: {}", String.valueOf(err));
            system.scheduler().scheduleOnce(Duration.ofSeconds(2), () -> load(system, timeout), system.executionContext());
        });
    }

    /** Asks again every {@code every}. When the entity does not answer, the node keeps the policy it has. */
    public void refresh(ActorSystem<?> system, Duration timeout, Duration every) {
        if (every.isZero() || every.isNegative()) return;
        system.scheduler().scheduleWithFixedDelay(every, every, () -> ask(system, timeout).whenComplete((p, err) -> {
            if (p != null) put(p);
        }), system.executionContext());
    }

    private static CompletionStage<Policy> ask(ActorSystem<?> system, Duration timeout) {
        return ClusterSharding.get(system).entityRefFor(PolicyEntity.TYPE_KEY, PolicyEntity.ID)
                .ask(PolicyEntity.Get::new, timeout);
    }

    public void publish(Policy p) {
        put(p);
        topic.tell(Topic.publish(new Update(p)));
    }

    public void put(Policy p) {
        boolean newer;
        synchronized (this) {
            newer = p != null && p.version() > current.version();
            if (p != null && p.version() >= current.version()) current = p;
        }
        if (p != null) loaded.complete(null);
        com.provenmap.kin.activity.ActivityFeed feed = reportTo;
        if (newer && feed != null) {
            feed.publish("policy", feed.node(), "PolicyApplied", com.provenmap.kin.json.Json.object().put("version", p.version()));
        }
    }

    private volatile com.provenmap.kin.activity.ActivityFeed reportTo;

    /** Each time this node takes a newer version, it says so on the activity feed, so a console shows which nodes have it. */
    public void reportTo(com.provenmap.kin.activity.ActivityFeed feed) {
        this.reportTo = feed;
    }

    public Policy current() {
        return current;
    }
}
