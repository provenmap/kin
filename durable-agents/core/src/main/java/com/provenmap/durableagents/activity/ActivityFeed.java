package com.provenmap.durableagents.activity;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.json.Json;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Props;
import org.apache.pekko.actor.typed.pubsub.Topic;
import org.apache.pekko.cluster.typed.Cluster;

import java.time.Instant;

/** Publishes {@link Activity} notices to a cluster-wide topic. Delivery is best effort. */
public final class ActivityFeed {

    public static final String TOPIC = "durable-agents-activity";

    private final ActorRef<Topic.Command<Activity>> topic;
    private final String node;

    public ActivityFeed(ActorSystem<?> system) {
        this.topic = system.systemActorOf(Topic.create(Activity.class, TOPIC), "durable-agents-activity-topic", Props.empty());
        this.node = Cluster.get(system).selfMember().address().toString();
    }

    public void publish(String entityType, String entityId, String kind, JsonNode data) {
        topic.tell(Topic.publish(new Activity(Instant.now(), node, entityType, entityId, kind,
                data == null ? Json.object() : data)));
    }

    public void subscribe(ActorRef<Activity> subscriber) {
        topic.tell(Topic.subscribe(subscriber));
    }

    public String node() {
        return node;
    }
}
