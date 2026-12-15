package io.durableagents.viewer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.durableagents.activity.Activity;
import io.durableagents.activity.ActivityFeed;
import io.durableagents.json.Json;
import org.apache.pekko.NotUsed;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.Props;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.stream.OverflowStrategy;
import org.apache.pekko.stream.javadsl.BroadcastHub;
import org.apache.pekko.stream.javadsl.Keep;
import org.apache.pekko.stream.javadsl.Sink;
import org.apache.pekko.stream.javadsl.Source;
import org.apache.pekko.stream.javadsl.SourceQueueWithComplete;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Listens to the cluster-wide activity topic on this node. Keeps the recent notices for a page that just opened,
 * remembers which node last reported each session and workflow instance, and fans notices out to open pages.
 */
final class ActivityHub {

    record Seen(String entityType, String entityId, String node, String lastKind, Instant at, String name,
                boolean stopped) {}

    private static final int RECENT = 300;

    private final Deque<Activity> recent = new ArrayDeque<>();
    private final Map<String, Seen> entities = new LinkedHashMap<>();
    private final SourceQueueWithComplete<Activity> queue;
    private final Source<Activity, NotUsed> broadcast;

    ActivityHub(ActorSystem<?> system, ActivityFeed feed) {
        Pair<SourceQueueWithComplete<Activity>, Source<Activity, NotUsed>> p = Source.<Activity>queue(1024, OverflowStrategy.dropHead())
                .toMat(BroadcastHub.of(Activity.class, 256), Keep.both())
                .run(system);
        this.queue = p.first();
        this.broadcast = p.second();
        broadcast.runWith(Sink.ignore(), system); // Keeps the hub flowing when no page is open.
        var listener = system.systemActorOf(Behaviors.receive(Activity.class).onMessage(Activity.class, a -> {
            record(a);
            queue.offer(a);
            return Behaviors.same();
        }).build(), "durable-agents-viewer-activity", Props.empty());
        feed.subscribe(listener);
    }

    Source<Activity, NotUsed> stream() {
        return broadcast;
    }

    private synchronized void record(Activity a) {
        recent.addLast(a);
        while (recent.size() > RECENT) recent.removeFirst();
        if (!"session".equals(a.entityType()) && !"workflow".equals(a.entityType())) return;
        String key = a.entityType() + "/" + a.entityId();
        Seen old = entities.get(key);
        String name = a.data().path("workflowId").asText(a.data().path("agentType").asText(old == null ? null : old.name()));
        boolean stopped = "EntityStopped".equals(a.kind());
        // A stop reported by a node that no longer holds the entity must not hide it on the node that does.
        if (stopped && old != null && !old.node().equals(a.node())) return;
        entities.remove(key);
        entities.put(key, new Seen(a.entityType(), a.entityId(), a.node(), a.kind(), a.at(), name, stopped));
        while (entities.size() > 2000) entities.remove(entities.keySet().iterator().next());
    }

    /** Ensures an entity found in the journal is listed even if this node never heard from it. */
    synchronized void known(String entityType, String entityId) {
        entities.putIfAbsent(entityType + "/" + entityId, new Seen(entityType, entityId, null, null, null, null, true));
    }

    synchronized ArrayNode recentJson() {
        ArrayNode a = Json.mapper().createArrayNode();
        for (Activity x : recent) a.add(json(x));
        return a;
    }

    synchronized ArrayNode entitiesJson(String type) {
        ArrayNode a = Json.mapper().createArrayNode();
        for (Seen s : entities.values()) {
            if (type != null && !type.equals(s.entityType())) continue;
            ObjectNode o = Json.object().put("entityType", s.entityType()).put("entityId", s.entityId())
                    .put("node", s.node()).put("lastKind", s.lastKind()).put("name", s.name())
                    .put("at", s.at() == null ? null : s.at().toString()).put("active", !s.stopped());
            a.add(o);
        }
        return a;
    }

    static ObjectNode json(Activity a) {
        ObjectNode o = Json.object().put("at", a.at().toString()).put("node", a.node())
                .put("entityType", a.entityType()).put("entityId", a.entityId()).put("kind", a.kind());
        o.set("data", a.data() == null ? Json.object() : (JsonNode) a.data());
        return o;
    }
}
