package com.provenmap.durableagents.extension;

import com.provenmap.durableagents.activity.ActivityFeed;
import com.provenmap.durableagents.internal.JsonSerializable;
import com.provenmap.durableagents.json.Json;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Behavior;
import org.apache.pekko.actor.typed.Props;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.actor.typed.pubsub.Topic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Checks that every node of the cluster runs the same extensions. Sessions and workflows move between nodes, so a
 * node without, say, the governance module would run its sessions with none of the live policy: no paused tools, no
 * blocked models, no policy budgets. Each node says which extensions it has on a cluster topic, again every 30
 * seconds, and a node that hears a different list logs an error and puts {@code ExtensionsDiffer} on the activity
 * feed. It does not stop the node: which node is the odd one out is for the people running it to decide.
 */
public final class ExtensionCheck {

    public static final String TOPIC = "durable-agents-extensions";
    static final Duration EVERY = Duration.ofSeconds(30);
    private static final Logger log = LoggerFactory.getLogger(ExtensionCheck.class);

    /** One node's extensions, by class name, sorted. */
    public record Announce(String node, List<String> extensions) implements JsonSerializable {}

    private final String node;
    private final List<String> mine;
    private final ActivityFeed activity;
    private final Map<String, List<String>> differ = new ConcurrentHashMap<>();

    public ExtensionCheck(ActorSystem<?> system, ActivityFeed activity, List<RuntimeExtension> extensions) {
        this.node = activity.node();
        this.mine = extensions.stream().map(e -> e.getClass().getName()).sorted().toList();
        this.activity = activity;
        ActorRef<Topic.Command<Announce>> topic = system.systemActorOf(Topic.create(Announce.class, TOPIC),
                "durable-agents-extensions-topic", Props.empty());
        Behavior<Announce> listener = Behaviors.receiveMessage(a -> {
            heard(a);
            return Behaviors.same();
        });
        ActorRef<Announce> ref = system.systemActorOf(listener, "durable-agents-extensions-check", Props.empty());
        topic.tell(Topic.subscribe(ref));
        // Again and again, so nodes that join later hear it, and a topic that was not ready yet does not lose it.
        system.scheduler().scheduleAtFixedRate(Duration.ofSeconds(1), EVERY,
                () -> topic.tell(Topic.publish(new Announce(node, mine))), system.executionContext());
    }

    void heard(Announce a) {
        if (a.node().equals(node)) return;
        if (a.extensions().equals(mine)) {
            differ.remove(a.node());
            return;
        }
        List<String> before = differ.put(a.node(), a.extensions());
        if (a.extensions().equals(before)) return; // said once already
        log.error("Node {} runs extensions {} but this node ({}) runs {}. Every node must add the same extensions to "
                + "the DurableAgents builder; sessions on a node without one run without it.", a.node(), a.extensions(), node, mine);
        activity.publish("cluster", a.node(), "ExtensionsDiffer", Json.object().put("node", a.node())
                .put("theirs", String.join(", ", a.extensions())).put("ours", String.join(", ", mine)));
    }

    /** Other nodes whose extensions differ from this node's, with theirs. Empty when every node agrees. */
    public Map<String, List<String>> differences() {
        return new TreeMap<>(differ);
    }

    public List<String> extensions() {
        return mine;
    }
}
