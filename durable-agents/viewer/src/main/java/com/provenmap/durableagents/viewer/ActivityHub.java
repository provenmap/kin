package com.provenmap.durableagents.viewer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.activity.Activity;
import com.provenmap.durableagents.activity.ActivityFeed;
import com.provenmap.durableagents.json.Json;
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
                boolean stopped, String state, String subject, String lastNodeId) {}

    /**
     * An entity that started on another node: its node stopped, or its shard moved. {@code lastKind} and
     * {@code lastNodeId} are what it was doing when last heard of on the old node.
     */
    record Move(String entityType, String entityId, String from, String to, Instant at, String lastKind,
                String lastNodeId, String state) {}

    /** One piece of work passing from one participant to another, for the work map. */
    record Flow(long at, String from, String to, String kind, String entityType, String entityId) {}

    /** An open task, as the inbox notices describe it. */
    record OpenTask(String id, String assignee, String role, String from, Instant openedAt) {}

    static final int RECENT = 300;
    static final Duration FLOW_WINDOW = Duration.ofMinutes(15);
    static final Duration BUCKET = Duration.ofSeconds(10);
    static final int BUCKETS = 90; // 15 minutes

    /** The floor's counters, in the order the page shows them. */
    static final List<String> COUNTERS = List.of("sessionsActive", "workflowsRunning", "tasksWaiting", "robotsBusy",
            "tokensPerMinute", "spendToday");

    private final Deque<Activity> recent = new ArrayDeque<>();
    private final Map<String, Seen> entities = new LinkedHashMap<>();
    private final Map<String, OpenTask> openTasks = new LinkedHashMap<>();
    private final Set<String> peopleTasks = new HashSet<>();
    private final Deque<Flow> flows = new ArrayDeque<>();
    private final Map<String, Double> instanceCost = new LinkedHashMap<>();
    private final Deque<Move> moves = new ArrayDeque<>();
    private final Deque<long[]> tokenTimes = new ArrayDeque<>(); // [epochMillis, tokens]
    private final Map<String, double[]> series = new LinkedHashMap<>();
    private long lastBucket = -1;
    private LocalDate spendDay = LocalDate.now(ZoneOffset.UTC);
    private double spendToday;
    private final Map<String, double[]> agentToday = new LinkedHashMap<>(); // agent type -> [tokens, spend]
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
        while (openTasks.size() > 20_000) openTasks.remove(openTasks.keySet().iterator().next());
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
        if (!stopped && old != null && old.node() != null && a.node() != null && !old.node().equals(a.node())) {
            moves.addLast(new Move(type, a.entityId(), old.node(), a.node(), a.at(), old.lastKind(), old.lastNodeId(), old.state()));
            while (moves.size() > 2000) moves.removeFirst();
        }
        String lastNodeId = d.hasNonNull("nodeId") ? d.get("nodeId").asText() : old == null ? null : old.lastNodeId();
        entities.remove(key);
        entities.put(key, new Seen(type, a.entityId(), a.node(), a.kind(), a.at(), name, stopped, state, subject, lastNodeId));
        while (entities.size() > 5000) entities.remove(entities.keySet().iterator().next());
    }

    /** Spend, tokens and open tasks, from the notices that carry them. */
    private void count(Activity a, JsonNode d) {
        String from = d.path("from").asText(null), to = d.path("to").asText(null);
        if (from != null && to != null && !from.isEmpty() && !to.isEmpty()) {
            flows.addLast(new Flow(a.at().toEpochMilli(), from, to, a.kind(), a.entityType(), a.entityId()));
        }
        long flowCut = System.currentTimeMillis() - FLOW_WINDOW.toMillis();
        while (!flows.isEmpty() && (flows.peekFirst().at() < flowCut || flows.size() > 100_000)) flows.removeFirst();
        switch (a.kind()) {
            case "TurnCompleted", "TurnFailed", "TurnCancelled", "TurnEnded" -> {
                // An agent step's turn id starts with its workflow instance: "<instance>/<step>/a<n>".
                String turnId = d.path("turnId").asText("");
                int slash = turnId.indexOf('/');
                if (slash > 0) {
                    String instance = turnId.substring(0, slash);
                    if (entities.containsKey("workflow/" + instance)) {
                        instanceCost.merge(instance, d.path("cost").asDouble(0), Double::sum);
                        while (instanceCost.size() > 5000) instanceCost.remove(instanceCost.keySet().iterator().next());
                    }
                }
            }
            case "ModelCallFinished" -> {
                long tokens = d.path("inputTokens").asLong(0) + d.path("outputTokens").asLong(0);
                tokenTimes.addLast(new long[]{a.at().toEpochMilli(), tokens});
                LocalDate day = a.at().atZone(ZoneOffset.UTC).toLocalDate();
                if (!day.equals(spendDay)) { spendDay = day; spendToday = 0; agentToday.clear(); }
                spendToday += d.path("cost").asDouble(0);
                double[] at = agentToday.computeIfAbsent(d.path("agentType").asText("?"), k -> new double[2]);
                at[0] += tokens;
                at[1] += d.path("cost").asDouble(0);
            }
            case "TaskOpened" -> {
                openTasks.put(a.entityId(), new OpenTask(a.entityId(), d.path("assignee").asText(null),
                        d.path("role").asText(null), d.path("from").asText(null), a.at()));
                // Tasks for agents and robots go through the inbox too; "waiting for people" counts the rest.
                String assignee = d.path("assignee").asText("");
                if (!assignee.startsWith("agent:") && !assignee.startsWith("robot:")) peopleTasks.add(a.entityId());
            }
            case "TaskAssigned" -> {
                if (!"inbox".equals(a.entityType())) break;
                String assignee = d.path("assignee").asText("");
                OpenTask t = openTasks.get(a.entityId());
                if (t != null) openTasks.put(t.id(), new OpenTask(t.id(), assignee, t.role(), t.from(), t.openedAt()));
                if (assignee.startsWith("agent:") || assignee.startsWith("robot:")) peopleTasks.remove(a.entityId());
                else if (t != null) peopleTasks.add(a.entityId());
            }
            case "TaskEscalated" -> {
                OpenTask t = openTasks.get(a.entityId());
                if (t != null && "inbox".equals(a.entityType())) {
                    openTasks.put(t.id(), new OpenTask(t.id(), null, d.path("role").asText(t.role()), t.from(), t.openedAt()));
                }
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
                new Seen(entityType, entityId, null, null, null, null, true, null, null, null));
    }

    /** The workflow types heard of so far. */
    synchronized Set<String> workflowTypes() {
        Set<String> types = new HashSet<>();
        for (Seen s : entities.values()) if ("workflow".equals(s.entityType()) && s.name() != null) types.add(s.name());
        return types;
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
        if (!LocalDate.now(ZoneOffset.UTC).equals(spendDay)) { spendDay = LocalDate.now(ZoneOffset.UTC); spendToday = 0; agentToday.clear(); }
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

    // ------------------------------------------------------------------------------------------- work map

    /**
     * Who passed work to whom within the window: participants (workflow types, agent types, tools, roles, people,
     * robots, systems, triggers) and the edges between them, with counts, the kinds of notice behind them and the
     * latest instances that used each edge.
     */
    synchronized ObjectNode flowsJson(Duration window) {
        long cut = System.currentTimeMillis() - window.toMillis();
        Map<String, int[]> nodeCounts = new LinkedHashMap<>();
        Map<String, ObjectNode> edges = new LinkedHashMap<>();
        Map<String, Deque<Flow>> recentByEdge = new LinkedHashMap<>();
        for (Flow f : flows) {
            if (f.at() < cut) continue;
            nodeCounts.computeIfAbsent(f.from(), k -> new int[1])[0]++;
            nodeCounts.computeIfAbsent(f.to(), k -> new int[1])[0]++;
            String key = f.from() + "\u0000" + f.to();
            ObjectNode e = edges.computeIfAbsent(key, k -> {
                ObjectNode o = Json.object().put("from", f.from()).put("to", f.to()).put("count", 0);
                o.putObject("kinds");
                return o;
            });
            e.put("count", e.get("count").asInt() + 1).put("last", Instant.ofEpochMilli(f.at()).toString());
            ObjectNode kinds = (ObjectNode) e.get("kinds");
            kinds.put(f.kind(), kinds.path(f.kind()).asInt(0) + 1);
            Deque<Flow> r = recentByEdge.computeIfAbsent(key, k -> new ArrayDeque<>());
            r.addLast(f);
            if (r.size() > 8) r.removeFirst();
        }
        ObjectNode out = Json.object().put("windowSeconds", window.toSeconds()).put("since", since.toString());
        ArrayNode nodes = out.putArray("nodes");
        nodeCounts.forEach((id, n) -> {
            int i = id.indexOf(':');
            nodes.addObject().put("id", id).put("kind", i > 0 ? id.substring(0, i) : "other")
                    .put("label", i > 0 ? id.substring(i + 1) : id).put("count", n[0]);
        });
        ArrayNode list = out.putArray("edges");
        edges.forEach((key, e) -> {
            ArrayNode recent = e.putArray("recent");
            var it = recentByEdge.get(key).descendingIterator();
            while (it.hasNext()) {
                Flow f = it.next();
                recent.addObject().put("entityType", f.entityType()).put("entityId", f.entityId()).put("kind", f.kind())
                        .put("at", Instant.ofEpochMilli(f.at()).toString());
            }
            list.add(e);
        });
        return out;
    }

    // ------------------------------------------------------------------------------------------- agents and costs

    /**
     * The flows one workflow instance caused, in order: its own notices and those of the sessions that ran its agent
     * steps (their ids carry the instance id). This is the instance's journey across the work map.
     */
    synchronized ObjectNode journeyJson(String instanceId) {
        ObjectNode out = Json.object().put("instanceId", instanceId);
        ArrayNode list = out.putArray("flows");
        for (Flow f : flows) {
            String id = f.entityId();
            boolean mine = id.equals(instanceId) || id.contains("|" + instanceId + "/") || id.endsWith("|" + instanceId)
                    || id.startsWith("workflow:" + instanceId + ":");
            if (!mine) continue;
            list.addObject().put("from", f.from()).put("to", f.to()).put("kind", f.kind())
                    .put("at", Instant.ofEpochMilli(f.at()).toString()).put("entityType", f.entityType()).put("entityId", id);
        }
        return out;
    }

    /** Tokens and spend today (UTC) for one agent type, from the model calls this hub has heard since it started. */
    synchronized double[] agentToday(String agentType) {
        double[] v = agentToday.get(agentType);
        return v == null ? new double[2] : v.clone();
    }

    /** The latest session of an agent type whose last turn completed, or null. */
    synchronized String latestFinishedSession(String agentType) {
        String found = null;
        for (Seen s : entities.values()) {
            if ("session".equals(s.entityType()) && s.entityId().startsWith(agentType + "|") && "TurnCompleted".equals(s.lastKind())) {
                found = s.entityId().substring(agentType.length() + 1);
            }
        }
        return found;
    }

    /** Entities that moved node since the viewer started, newest last. */
    synchronized List<Move> moves() {
        return List.copyOf(moves);
    }

    /** Open tasks an agent's sessions raised (approvals and unknown outcomes), by agent type. */
    synchronized Map<String, Integer> openTasksByAgent() {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (OpenTask t : openTasks.values()) {
            if (t.from() != null && t.from().startsWith("agent:")) m.merge(t.from().substring(6), 1, Integer::sum);
        }
        return m;
    }

    /** The open tasks a participant holds, oldest first. */
    synchronized List<OpenTask> openTasksOf(String participant) {
        List<OpenTask> list = new java.util.ArrayList<>();
        for (OpenTask t : openTasks.values()) if (participant.equals(t.assignee())) list.add(t);
        list.sort(java.util.Comparator.comparing(OpenTask::openedAt));
        return list;
    }

    /** Average model cost per finished instance, by workflow type, over the instances this hub has seen finish. */
    synchronized ArrayNode workflowCostsJson() {
        Map<String, double[]> byType = new LinkedHashMap<>(); // [instances, cost]
        for (Seen s : entities.values()) {
            if (!"workflow".equals(s.entityType()) || s.name() == null) continue;
            if (!"finished".equals(s.state()) && !"failed".equals(s.state())) continue;
            double[] v = byType.computeIfAbsent(s.name(), k -> new double[2]);
            v[0]++;
            v[1] += instanceCost.getOrDefault(s.entityId(), 0.0);
        }
        ArrayNode a = Json.mapper().createArrayNode();
        byType.forEach((name, v) -> a.addObject().put("workflowId", name).put("instances", (long) v[0])
                .put("totalCost", v[1]).put("averageCost", v[0] == 0 ? 0 : v[1] / v[0]));
        return a;
    }

    static ObjectNode json(Activity a) {
        ObjectNode o = Json.object().put("at", a.at().toString()).put("node", a.node())
                .put("entityType", a.entityType()).put("entityId", a.entityId()).put("kind", a.kind());
        o.set("data", a.data() == null ? Json.object() : (JsonNode) a.data());
        return o;
    }
}
