package com.provenmap.durableagents.agent.internal;

import com.provenmap.durableagents.internal.JsonSerializable;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.Props;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.pubsub.Topic;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * This node's copy of every agent type's operator status, so sessions can check it without a round trip.
 * Filled from the control entities at startup and kept current through a cluster topic.
 */
public final class AgentControlCache {

    public static final String TOPIC = "durable-agents-agent-control";

    /** Wraps a status for the topic. */
    public record Update(AgentControlEntity.Status status) implements JsonSerializable {}

    private final Map<String, AgentControlEntity.Status> statuses = new ConcurrentHashMap<>();
    private final ActorRef<Topic.Command<Update>> topic;

    public AgentControlCache(ActorSystem<?> system) {
        this.topic = system.systemActorOf(Topic.create(Update.class, TOPIC), "durable-agents-control-topic", Props.empty());
        Behavior<Update> listener = Behaviors.receiveMessage(u -> {
            statuses.put(u.status().agentType(), u.status());
            return Behaviors.same();
        });
        ActorRef<Update> ref = system.systemActorOf(listener, "durable-agents-control-cache", Props.empty());
        topic.tell(Topic.subscribe(ref));
    }

    public void publish(AgentControlEntity.Status status) {
        statuses.put(status.agentType(), status);
        topic.tell(Topic.publish(new Update(status)));
    }

    public void put(AgentControlEntity.Status status) {
        statuses.put(status.agentType(), status);
    }

    public boolean isPaused(String agentType) {
        AgentControlEntity.Status s = statuses.get(agentType);
        return s != null && s.paused();
    }

    /** The operator-chosen version, or null to use the newest registered one. */
    public String activeVersion(String agentType) {
        AgentControlEntity.Status s = statuses.get(agentType);
        return s == null ? null : s.activeVersion();
    }
}
