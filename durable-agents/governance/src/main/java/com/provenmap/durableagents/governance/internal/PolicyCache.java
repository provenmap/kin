package com.provenmap.durableagents.governance.internal;

import com.provenmap.durableagents.governance.Policy;
import com.provenmap.durableagents.internal.JsonSerializable;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.Props;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.pubsub.Topic;
import org.apache.pekko.cluster.sharding.typed.javadsl.ClusterSharding;

import java.time.Duration;

/**
 * This node's copy of the current policy, read on every turn and tool call without a round trip. Filled from the
 * policy entity at start-up and kept current through a cluster topic; an older version never replaces a newer one.
 */
public final class PolicyCache {

    public static final String TOPIC = "durable-agents-policy";

    public record Update(Policy policy) implements JsonSerializable {}

    private volatile Policy current = Policy.empty();
    private final ActorRef<Topic.Command<Update>> topic;

    public PolicyCache(ActorSystem<?> system) {
        this.topic = system.systemActorOf(Topic.create(Update.class, TOPIC), "durable-agents-policy-topic", Props.empty());
        Behavior<Update> listener = Behaviors.receiveMessage(u -> {
            put(u.policy());
            return Behaviors.same();
        });
        ActorRef<Update> ref = system.systemActorOf(listener, "durable-agents-policy-cache", Props.empty());
        topic.tell(Topic.subscribe(ref));
    }

    /** Asks the policy entity for the current policy, again every few seconds until it answers. */
    public void load(ActorSystem<?> system, Duration timeout) {
        ClusterSharding.get(system).entityRefFor(PolicyEntity.TYPE_KEY, PolicyEntity.ID)
                .<Policy>ask(PolicyEntity.Get::new, timeout)
                .whenComplete((p, err) -> {
                    if (p != null) put(p);
                    else system.scheduler().scheduleOnce(Duration.ofSeconds(2), () -> load(system, timeout),
                            system.executionContext());
                });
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
        com.provenmap.durableagents.activity.ActivityFeed feed = reportTo;
        if (newer && feed != null) {
            feed.publish("policy", feed.node(), "PolicyApplied", com.provenmap.durableagents.json.Json.object().put("version", p.version()));
        }
    }

    private volatile com.provenmap.durableagents.activity.ActivityFeed reportTo;

    /** Each time this node takes a newer version, it says so on the activity feed, so a console shows which nodes have it. */
    public void reportTo(com.provenmap.durableagents.activity.ActivityFeed feed) {
        this.reportTo = feed;
    }

    public Policy current() {
        return current;
    }
}
