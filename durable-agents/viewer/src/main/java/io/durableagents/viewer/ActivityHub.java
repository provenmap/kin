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

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Listens to the cluster-wide activity topic on this node. Keeps the recent notices for a page that just opened,
 * remembers which node last reported each session, workflow instance and robot and what state it is in, keeps the
 * live floor's counters and their last 15 minutes, and fans notices out to open pages.
 *
 * <p>The hub knows only what it has heard since this node started, plus the ids the journal scan adds. Counters
 * such as spend today start at zero when the viewer's node starts.
 */
final class ActivityHub {

    /**
     * One entity as this node last heard of it. {@code state} is one of running, waiting, retrying, failed,
     * finished or idle; {@code stopped} means its node passivated it (or it was never seen alive).
     */
    record Seen(String entityType, String entityId, String node, String lastKind, Instant at, String name,
                boolean stopped, String state, String subject) {}

    static final int RECENT = 300;
    static final Duration BUCKET = Duration.ofSeconds(10);
    static final int BUCKETS = 90; // 15 minutes

    /** The floor's counters, in the order the page shows them. */
    static final List<String> COUNTERS = List.of("sessionsActive", "workflowsRunning", "tasksWaiting", "robotsBusy",
            "tokensPerMinute", "spendToday");

    private final Deque<Activity> recent = new ArrayDeque<>();
    private final Map<String, Seen> entities = new LinkedHashMap<>();
    private final Set<String> openTasks = new HashSet<>();
    private final Set<String> peopleTasks = new HashSet<>();
    private final Deque<long[]> tokenTimes = new ArrayDeque<>(); // [epochMillis, tokens]
    private final Map<String, double[]> series = new LinkedHashMap<>();
    private long lastBucket = -1;
    private LocalDate spendDay = LocalDate.now(ZoneOffset.UTC);
    private double spendToday;
    private final Instant since = Instant.now();
    private final SourceQueueWithComplete<Activity> queue;
    private final Source<Activity, NotUsed> broadcast;

    ActivityHub(ActorSystem<?> system, ActivityFeed feed) {
        for (String c : COUNTERS) series.put(c, new double[BUCKETS]);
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
        system.scheduler().scheduleAtFixedRate(BUCKET, BUCKET, this::sample, system.executionContext());
    }

    Source<Activity, NotUsed> stream() {
        return broadcast;
    }

    private synchronized void record(Activity a) {
        recent.addLast(a);
        while (recent.size() > RECENT) recent.removeFirst();
        JsonNode d = a.data() == null ? Json.object() : a.data();
        count(a, d);
        String type = a.entityType();
        if (!"session".equals(type) && !"workflow".equals(type) && !"robot".equals(type)) return;
        String key = type + "/" + a.entityId();
        Seen old = entities.get(key);
        String name = d.path("workflowId").asText(d.path("agentType").asText(old == null ? null : old.name()));
        if ("robot".equals(type)) name = a.entityId();
        boolean stopped = "EntityStopped".equals(a.kind());
        // A stop reported by a node that no longer holds the entity must not hide it on the node that does.
        if (stopped && old != null && old.node() != null && !old.node().equals(a.node())) return;
        String subject = d.hasNonNull("subjectId") ? d.get("subjectId").asText() : old == null ? null : old.subject();
        String state = stateAfter(type, a.kind(), d, old == null ? null : old.state());
        entities.remove(key);
        entities.put(key, new Seen(type, a.entityId(), a.node(), a.kind(), a.at(), name, stopped, state, subject));
        while (entities.size() > 5000) entities.remove(entities.keySet().iterator().next());
    }

    /** Spend, tokens and open tasks, from the notices that carry them. */
    private void count(Activity a, JsonNode d) {
        switch (a.kind()) {
            case "ModelCallFinished" -> {
                long tokens = d.path("inputTokens").asLong(0) + d.path("outputTokens").asLong(0);
                tokenTimes.addLast(new long[]{a.at().toEpochMilli(), tokens});
                LocalDate day = a.at().atZone(ZoneOffset.UTC).toLocalDate();
                if (!day.equals(spendDay)) { spendDay = day; spendToday = 0; }
                spendToday += d.path("cost").asDouble(0);
            }
            case "TaskOpened" -> {
                openTasks.add(a.entityId());
                // Tasks for agents and robots go through the inbox too; "waiting for people" counts the rest.
                String assignee = d.path("assignee").asText("");
                if (!assignee.startsWith("agent:") && !assignee.startsWith("robot:")) peopleTasks.add(a.entityId());
            }
            case "TaskAssigned" -> {
                String assignee = d.path("assignee").asText("");
                if (assignee.startsWith("agent:") || assignee.startsWith("robot:")) peopleTasks.remove(a.entityId());
                else if (openTasks.contains(a.entityId())) peopleTasks.add(a.entityId());
            }
            case "TaskClosed" -> { openTasks.remove(a.entityId()); peopleTasks.remove(a.entityId()); }
            default -> { }
        }
        long cut = System.currentTimeMillis() - 60_000;
        while (!tokenTimes.isEmpty() && tokenTimes.peekFirst()[0] < cut) tokenTimes.removeFirst();
    }

    /** What an activity notice says about its entity's state. Kinds that say nothing keep the old state. */
    static String stateAfter(String type, String kind, JsonNode d, String old) {
        if ("EntityStarted".equals(kind)) return old == null ? "idle" : old;
        if ("EntityStopped".equals(kind)) return old;
        switch (type) {
            case "session" -> {
                return switch (kind) {
                    case "TurnStarted", "ModelCallStarted", "ModelCallFinished", "ToolCallStarted", "ToolCallFinished",
                         "ApprovalDecided", "SessionResumed", "AgentResultArrived", "AgentCallFinished", "SkillLoaded",
                         "HistorySummarised" -> "running";
                    case "ApprovalRequested", "ApprovalEscalated", "ToolOutcomeUnknown", "SessionPaused" -> "waiting";
                    case "AgentCallStarted" -> "CALL".equals(d.path("mode").asText()) ? "waiting" : "running";
                    case "ModelCallFailed" -> "retrying";
                    case "ToolCallFailed" -> d.path("willRetry").asBoolean(false) ? "retrying" : "running";
                    case "OutputRejected" -> "retrying";
                    case "TurnFailed", "TurnRefused", "BudgetExceeded" -> "failed";
                    case "TurnCompleted", "TurnCancelled", "TurnEnded", "TurnHandedOff" -> "idle";
                    default -> old == null ? "idle" : old;
                };
            }
            case "workflow" -> {
                return switch (kind) {
                    case "WorkflowStarted", "StepFinished", "BranchesForked", "BranchesJoined", "Decided",
                         "DecisionTaken", "PlanAccepted", "StepSkipped" -> "running";
                    case "StepStarted" -> switch (d.path("type").asText("")) {
                        case "human", "task", "external", "timer", "event", "subflow", "plan", "robot" -> "waiting";
                        default -> "running";
                    };
                    case "TaskAssigned", "HumanTaskEscalated", "StepOutcomeUnknown", "TaskEscalated" -> "waiting";
                    case "StepRetried" -> "retrying";
                    case "StepFailed", "PlanFailed", "PlanRejected" -> old == null ? "running" : old;
                    case "WorkflowCompleted" -> "finished";
                    case "WorkflowFailed", "WorkflowCancelled" -> "failed";
                    case "WorkflowCompensating" -> "retrying";
                    default -> old == null ? "running" : old;
                };
            }
            case "robot" -> {
                return switch (kind) {
                    case "RobotTaskAccepted", "RobotTaskProgress" -> "running";
                    case "RobotTaskDone", "RobotTaskCancelled" -> "idle";
                    case "RobotTaskExpired" -> "failed";
                    default -> old == null ? "idle" : old;
                };
            }
            default -> {
                return old;
            }
        }
    }

    /** Ensures an entity found in the journal is listed even if this node never heard from it. */
    synchronized void known(String entityType, String entityId) {
        entities.putIfAbsent(entityType + "/" + entityId,
                new Seen(entityType, entityId, null, null, null, null, true, null, null));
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
                    .put("at", s.at() == null ? null : s.at().toString()).put("active", !s.stopped())
                    .put("state", s.state()).put("subjectId", s.subject());
            a.add(o);
        }
        return a;
    }

    // ------------------------------------------------------------------------------------------- the floor

    /** The counters now. Live entities are the ones not stopped; a session is active while a turn is in progress. */
    synchronized Map<String, Double> counters() {
        int sessions = 0, workflows = 0, robots = 0;
        for (Seen s : entities.values()) {
            if (s.stopped() || s.state() == null) continue;
            boolean busy = !"idle".equals(s.state()) && !"finished".equals(s.state()) && !"failed".equals(s.state());
            switch (s.entityType()) {
                case "session" -> { if (busy) sessions++; }
                case "workflow" -> { if (busy) workflows++; }
                case "robot" -> { if (busy) robots++; }
                default -> { }
            }
        }
        long cut = System.currentTimeMillis() - 60_000;
        long tokens = 0;
        for (long[] t : tokenTimes) if (t[0] >= cut) tokens += t[1];
        if (!LocalDate.now(ZoneOffset.UTC).equals(spendDay)) { spendDay = LocalDate.now(ZoneOffset.UTC); spendToday = 0; }
        Map<String, Double> c = new LinkedHashMap<>();
        c.put("sessionsActive", (double) sessions);
        c.put("workflowsRunning", (double) workflows);
        c.put("tasksWaiting", (double) peopleTasks.size());
        c.put("robotsBusy", (double) robots);
        c.put("tokensPerMinute", (double) tokens);
        c.put("spendToday", spendToday);
        return c;
    }

    /** Every ten seconds: the counters go into the current bucket, and the oldest bucket drops off. */
    private synchronized void sample() {
        long bucket = System.currentTimeMillis() / BUCKET.toMillis();
        if (lastBucket >= 0) {
            long shift = Math.min(BUCKETS, bucket - lastBucket);
            for (double[] s : series.values()) {
                if (shift > 0) {
                    System.arraycopy(s, (int) shift, s, 0, BUCKETS - (int) shift);
                    for (int i = BUCKETS - (int) shift; i < BUCKETS; i++) s[i] = Double.NaN;
                }
            }
        } else {
            for (double[] s : series.values()) java.util.Arrays.fill(s, Double.NaN);
        }
        lastBucket = bucket;
        counters().forEach((k, v) -> series.get(k)[BUCKETS - 1] = v);
    }

    /**
     * Counters, their last 15 minutes in ten-second buckets (null where the viewer was not yet running), and every
     * live entity with its node and state. Stopped entities are left out.
     */
    synchronized ObjectNode overviewJson() {
        ObjectNode out = Json.object().put("since", since.toString()).put("bucketSeconds", BUCKET.toSeconds());
        ObjectNode c = out.putObject("counters");
        Map<String, Double> now = counters();
        now.forEach(c::put);
        ObjectNode ser = out.putObject("series");
        series.forEach((k, v) -> {
            ArrayNode arr = ser.putArray(k);
            for (int i = 0; i < BUCKETS - 1; i++) {
                if (Double.isNaN(v[i])) arr.addNull();
                else arr.add(v[i]);
            }
            arr.add(now.get(k));
        });
        ArrayNode list = out.putArray("entities");
        for (Seen s : entities.values()) {
            if (s.stopped() || s.node() == null) continue;
            ArrayNode e = list.addArray();
            e.add(s.entityType().substring(0, 1)).add(s.entityId()).add(s.node()).add(s.state())
                    .add(s.name()).add(s.at() == null ? null : s.at().toString()).add(s.subject());
        }
        return out;
    }

    static ObjectNode json(Activity a) {
        ObjectNode o = Json.object().put("at", a.at().toString()).put("node", a.node())
                .put("entityType", a.entityType()).put("entityId", a.entityId()).put("kind", a.kind());
        o.set("data", a.data() == null ? Json.object() : (JsonNode) a.data());
        return o;
    }
}
