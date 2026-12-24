package com.provenmap.durableagents.viewer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.agent.internal.AgentSessionEntity;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.replay.JournalReader;
import com.provenmap.durableagents.replay.Replay;
import com.provenmap.durableagents.replay.ReplayOptions;
import com.provenmap.durableagents.replay.ReplayReport;
import com.provenmap.durableagents.workflow.GraphSpecs;
import com.provenmap.durableagents.workflow.internal.WorkflowEntity;
import org.apache.pekko.actor.typed.ActorSystem;
import org.apache.pekko.actor.typed.receptionist.Receptionist;
import org.apache.pekko.actor.typed.javadsl.AskPattern;
import org.apache.pekko.cluster.Member;
import org.apache.pekko.cluster.sharding.ShardRegion;
import org.apache.pekko.cluster.sharding.typed.GetClusterShardingStats;
import org.apache.pekko.cluster.sharding.typed.javadsl.ClusterSharding;
import org.apache.pekko.cluster.typed.Cluster;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.ServerBinding;
import org.apache.pekko.http.javadsl.model.ContentType;
import org.apache.pekko.http.javadsl.model.ContentTypes;
import org.apache.pekko.http.javadsl.model.HttpEntities;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.javadsl.model.MediaTypes;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.model.sse.ServerSentEvent;
import org.apache.pekko.http.javadsl.server.AllDirectives;
import org.apache.pekko.http.javadsl.server.PathMatchers;
import org.apache.pekko.http.javadsl.server.Route;
import org.apache.pekko.http.javadsl.unmarshalling.Unmarshaller;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import static org.apache.pekko.http.javadsl.marshalling.sse.EventStreamMarshalling.toEventStream;

/**
 * The dev viewer: a read-only page that shows running workflows, sessions, events and replay results, fed over
 * server-sent events. For development and demos; leave this module out of production builds.
 *
 * <pre>{@code
 * DevViewer.start(runtime, DevViewer.Options.local(8090));
 * }</pre>
 *
 * Nothing on the page changes the application's state. Running a replay writes only a report. In demo mode the
 * cluster view can stop a node (see {@link DemoNode}).
 */
public final class DevViewer extends AllDirectives {

    /**
     * @param demoMode shows the "stop node" button; also install {@link DemoNode} on every node
     */
    /**
     * @param showPayloads show inputs, outputs, prompts and replies from the payload store in the step drawer and the
     *                     session transcript. Off by default: payloads can hold customer data.
     */
    public record Options(String host, int port, boolean demoMode, String title, boolean showPayloads) {
        public Options(String host, int port, boolean demoMode, String title) {
            this(host, port, demoMode, title, false);
        }

        public static Options local(int port) {
            return new Options("127.0.0.1", port, false, "Durable Agents", false);
        }

        public Options withDemoMode(boolean on) {
            return new Options(host, port, on, title, showPayloads);
        }

        public Options withTitle(String t) {
            return new Options(host, port, demoMode, t, showPayloads);
        }

        public Options withPayloads(boolean on) {
            return new Options(host, port, demoMode, title, on);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(DevViewer.class);

    private final DurableAgents runtime;
    private final Options options;
    private final ActorSystem<?> system;
    private final ActivityHub hub;
    private final JournalReader journal;
    private final DemoControls controls;
    private final CallTrees calls;

    private DevViewer(DurableAgents runtime, Options options, DemoControls controls) {
        this.runtime = runtime;
        this.options = options;
        this.controls = controls == null ? DemoControls.NONE : controls;
        this.calls = new CallTrees(this::events);
        this.system = runtime.system();
        this.hub = new ActivityHub(system, runtime.activity());
        this.journal = new JournalReader(system);
    }

    /** Starts the viewer and completes with its HTTP binding. */
    public static CompletionStage<ServerBinding> start(DurableAgents runtime, Options options) {
        return start(runtime, options, DemoControls.NONE);
    }

    /** Starts the viewer with the application's demo controls, which the scenario panel uses in demo mode. */
    public static CompletionStage<ServerBinding> start(DurableAgents runtime, Options options, DemoControls controls) {
        DevViewer v = new DevViewer(runtime, options, controls);
        DemoNode.install(runtime.system(), options.demoMode());
        return Http.get(runtime.system()).newServerAt(options.host(), options.port()).bind(v.route())
                .thenApply(b -> {
                    log.info("Dev viewer at http://{}:{}/{}", options.host(), b.localAddress().getPort(),
                            options.demoMode() ? " (demo mode: nodes can be stopped from the page)" : "");
                    return b;
                });
    }

    /** Module files the page may load from js/: plain names only, so no path can leave the folder. */
    private static final java.util.regex.Pattern MODULE = java.util.regex.Pattern.compile("[a-z][a-z0-9-]*\\.js");

    Route route() {
        return concat(
                pathSingleSlash(() -> get(() -> resource("index.html", ContentTypes.TEXT_HTML_UTF8))),
                path("app.js", () -> get(() -> resource("app.js",
                        ContentTypes.create(MediaTypes.APPLICATION_JAVASCRIPT, org.apache.pekko.http.javadsl.model.HttpCharsets.UTF_8)))),
                path("app.css", () -> get(() -> resource("app.css",
                        ContentTypes.create(MediaTypes.TEXT_CSS, org.apache.pekko.http.javadsl.model.HttpCharsets.UTF_8)))),
                path(PathMatchers.segment("js").slash(PathMatchers.segment(MODULE)), name -> get(() -> resource("js/" + name,
                        ContentTypes.create(MediaTypes.APPLICATION_JAVASCRIPT, org.apache.pekko.http.javadsl.model.HttpCharsets.UTF_8)))),
                pathPrefix("api", () -> concat(
                        path("info", () -> get(() -> json(info()))),
                        path("recent", () -> get(() -> json(hub.recentJson()))),
                        path("overview", () -> get(() -> jsonAsync(overview()))),
                        // Batched: at high traffic a page gets one message every 250 ms, not one per notice.
                        path("stream", () -> get(() -> completeOK(hub.stream()
                                .groupedWithin(500, Duration.ofMillis(250))
                                .map(batch -> {
                                    ArrayNode arr = Json.mapper().createArrayNode();
                                    for (var a : batch) arr.add(ActivityHub.json(a));
                                    return ServerSentEvent.create(Json.write(arr));
                                })
                                .keepAlive(Duration.ofSeconds(15), ServerSentEvent::heartbeat), toEventStream()))),
                        path("cluster", () -> get(() -> jsonAsync(cluster()))),
                        pathPrefix("workflows", () -> concat(
                                pathEnd(() -> get(() -> jsonAsync(listEntities("workflow", WorkflowEntity.TYPE_KEY.name())))),
                                pathPrefix(PathMatchers.segment(), id -> concat(
                                        pathEnd(() -> get(() -> jsonAsync(workflow(id)))),
                                        pathPrefix("steps", () -> path(PathMatchers.segment(), key ->
                                                get(() -> jsonAsync(step(id, key))))),
                                        path("events", () -> get(() -> jsonAsync(events(Replay.PersistenceIds.workflow(id)))))))
                        )),
                        pathPrefix("sessions", () -> concat(
                                pathEnd(() -> get(() -> jsonAsync(listEntities("session", AgentSessionEntity.TYPE_KEY.name())))),
                                pathPrefix(PathMatchers.segment().slash(PathMatchers.segment()), (type, id) -> concat(
                                        path("events", () -> get(() -> jsonAsync(events(Replay.PersistenceIds.session(type, id))))),
                                        path("transcript", () -> get(() -> jsonAsync(transcript(type, id)))),
                                        path(PathMatchers.segment("turns").slash(PathMatchers.segment()).slash("calls"), turnId ->
                                                get(() -> jsonAsync(calls.tree(type, id, turnId)))))))),
                        pathPrefix("replays", () -> concat(
                                pathEnd(() -> concat(
                                        get(() -> json(replays())),
                                        post(() -> entity(Unmarshaller.entityToString(), body -> jsonAsync(runReplay(body)))))),
                                path(PathMatchers.segment(), id -> get(() -> runtime.replay().report(id)
                                        .map(r -> json(Json.toJson(r)))
                                        .orElseGet(() -> complete(StatusCodes.NOT_FOUND)))))),
                        path("participants", () -> get(() -> jsonAsync(participants()))),
                        path("flows", () -> get(() -> parameterOptional("instance", inst -> inst.isPresent()
                                ? json(hub.journeyJson(inst.get()))
                                : parameterOptional("window", w -> json(hub.flowsJson(window(w.orElse("5m")))))))),
                        path("topology", () -> get(() -> jsonAsync(topology()))),
                        path("agents", () -> get(() -> jsonAsync(agents()))),
                        path(PathMatchers.segment("demo").slash("starts"), () -> get(() -> json(starts()))),
                        path(PathMatchers.segment("demo").slash("start"), () -> post(() ->
                                entity(Unmarshaller.entityToString(), body -> startWork(body)))),
                        path(PathMatchers.segment("demo").slash("tasks"), () -> get(() -> jsonAsync(openTasks()))),
                        path(PathMatchers.segment("demo").slash("decide"), () -> post(() ->
                                entity(Unmarshaller.entityToString(), body -> decide(body)))),
                        path("failover", () -> get(() -> parameterOptional("workflow", wfId -> wfId.isPresent()
                                ? json(movesOf("workflow", wfId.get())) : jsonAsync(failover())))),
                        path(PathMatchers.segment("demo").slash("traffic"), () -> concat(
                                get(() -> json(Json.object().put("perMinute", controls.trafficPerMinute()))),
                                post(() -> entity(Unmarshaller.entityToString(), body -> traffic(body))))),
                        path(PathMatchers.segment("demo").slash("scenarios"), () -> get(() -> json(scenarios()))),
                        path(PathMatchers.segment("demo").slash("scenario"), () -> post(() ->
                                entity(Unmarshaller.entityToString(), body -> {
                                    if (!options.demoMode()) return complete(StatusCodes.FORBIDDEN, "Demo mode is off");
                                    String name = Json.parse(body).path("name").asText("");
                                    boolean known = false;
                                    for (JsonNode sc : scenarios()) known |= sc.path("name").asText().equals(name);
                                    if (!known) return complete(StatusCodes.NOT_FOUND, "No scenario " + name);
                                    return jsonAsync(scenario(body));
                                }))),
                        path(PathMatchers.segment("demo").slash("stop-node"), () -> post(() ->
                                entity(Unmarshaller.entityToString(), body -> stopNode(body)))),
                        path(PathMatchers.segment("demo").slash("robot-fault"), () -> post(() ->
                                entity(Unmarshaller.entityToString(), body -> robotFault(body)))),
                        path(PathMatchers.segment("demo").slash("robot-connection"), () -> post(() ->
                                entity(Unmarshaller.entityToString(), body -> robotConnection(body))))
                )));
    }

    // ------------------------------------------------------------------------------------------------

    private JsonNode info() {
        return Json.object().put("node", Cluster.get(system).selfMember().address().toString())
                .put("demoMode", options.demoMode()).put("title", options.title()).put("showPayloads", options.showPayloads())
                .put("trafficPerMinute", controls.trafficPerMinute())
                .put("answersTasks", answersTasks())
                // With work to start by hand and no traffic of its own, the page opens on the work map.
                .put("firstView", options.demoMode() && !controls.starts().isEmpty() && controls.trafficPerMinute() < 0 ? "map" : "floor")
                .put("agents", String.join(", ", runtime.registry().types()));
    }

    /** The live floor: cluster members, the hub's counters and live entities, and shard counts per node. */
    private CompletionStage<JsonNode> overview() {
        ObjectNode out = hub.overviewJson();
        out.put("self", Cluster.get(system).selfMember().address().toString()).put("demoMode", options.demoMode());
        ArrayNode members = out.putArray("members");
        var state = Cluster.get(system).state();
        java.util.Set<String> unreachable = new java.util.HashSet<>();
        state.getUnreachable().forEach(m -> unreachable.add(m.address().toString()));
        for (Member m : state.getMembers()) {
            ObjectNode o = members.addObject().put("address", m.address().toString()).put("status", m.status().toString())
                    .put("unreachable", unreachable.contains(m.address().toString()));
            ArrayNode roles = o.putArray("roles");
            m.getRoles().forEach(r -> { if (!r.startsWith("dc-")) roles.add(r); });
        }
        CompletableFuture<JsonNode> sessions = shardStats(AgentSessionEntity.TYPE_KEY.name(), AgentSessionEntity.TYPE_KEY);
        CompletableFuture<JsonNode> workflows = shardStats(WorkflowEntity.TYPE_KEY.name(), WorkflowEntity.TYPE_KEY);
        return sessions.thenCombine(workflows, (s, w) -> {
            out.set("sessionCounts", s);
            out.set("workflowCounts", w);
            return out;
        });
    }

    private CompletionStage<JsonNode> cluster() {
        ObjectNode out = Json.object().put("self", Cluster.get(system).selfMember().address().toString())
                .put("demoMode", options.demoMode());
        ArrayNode members = out.putArray("members");
        for (Member m : Cluster.get(system).state().getMembers()) {
            ObjectNode o = members.addObject().put("address", m.address().toString()).put("status", m.status().toString());
            ArrayNode roles = o.putArray("roles");
            m.getRoles().forEach(r -> { if (!r.startsWith("dc-")) roles.add(r); });
        }
        ArrayNode unreachable = out.putArray("unreachable");
        Cluster.get(system).state().getUnreachable().forEach(m -> unreachable.add(m.address().toString()));
        out.set("entities", hub.entitiesJson(null));
        CompletableFuture<JsonNode> sessions = shardStats(AgentSessionEntity.TYPE_KEY.name(), AgentSessionEntity.TYPE_KEY);
        CompletableFuture<JsonNode> workflows = shardStats(WorkflowEntity.TYPE_KEY.name(), WorkflowEntity.TYPE_KEY);
        return sessions.thenCombine(workflows, (s, w) -> {
            out.set("sessionCounts", s);
            out.set("workflowCounts", w);
            return out;
        });
    }

    private CompletableFuture<JsonNode> shardStats(String name,
                                                   org.apache.pekko.cluster.sharding.typed.javadsl.EntityTypeKey<?> key) {
        Duration timeout = Duration.ofSeconds(2);
        return AskPattern.<org.apache.pekko.cluster.sharding.typed.ClusterShardingQuery, ShardRegion.ClusterShardingStats>ask(
                        ClusterSharding.get(system).shardState(),
                        replyTo -> new GetClusterShardingStats(key, timeout, replyTo), timeout.plusSeconds(1), system.scheduler())
                .<JsonNode>thenApply(stats -> {
                    ObjectNode o = Json.object();
                    stats.getRegions().forEach((addr, region) -> {
                        int n = 0;
                        for (Object c : region.getStats().values()) n += ((Number) c).intValue();
                        o.put(addr.toString(), n);
                    });
                    return o;
                })
                .exceptionally(e -> Json.object())
                .toCompletableFuture();
    }

    private CompletionStage<JsonNode> listEntities(String entityType, String typeName) {
        return journal.persistenceIds(2000).exceptionally(e -> List.of()).thenApply(ids -> {
            String prefix = typeName + "|";
            for (String pid : ids) {
                if (pid.startsWith(prefix)) hub.known(entityType, pid.substring(prefix.length()));
            }
            return hub.entitiesJson(entityType);
        });
    }

    private CompletionStage<JsonNode> workflow(String instanceId) {
        return runtime.workflows().status(instanceId).thenCompose(status -> {
            ObjectNode out = Json.object();
            out.set("status", Json.toJson(status));
            if (status.workflowId() == null) return CompletableFuture.completedFuture((JsonNode) out);
            return runtime.workflows().specOf(instanceId)
                    .thenApply(spec -> {
                        if (spec != null) out.set("spec", spec);
                        return (JsonNode) out;
                    })
                    .exceptionally(e -> out);
        });
    }

    private CompletionStage<JsonNode> events(String persistenceId) {
        return journal.events(persistenceId).thenApply(list -> {
            ArrayNode a = Json.mapper().createArrayNode();
            for (Object e : list) a.add(EventJson.event(e));
            return a;
        });
    }

    /** One step's events, in order, with its inputs, outputs and state resolved when payloads are shown. */
    private CompletionStage<JsonNode> step(String instanceId, String stepKey) {
        return events(Replay.PersistenceIds.workflow(instanceId)).thenCompose(all -> {
            ArrayNode mine = Json.mapper().createArrayNode();
            for (JsonNode e : all) if (stepKey.equals(e.path("stepKey").asText(null))) mine.add(e);
            ObjectNode out = Json.object().put("instanceId", instanceId).put("stepKey", stepKey);
            out.set("events", mine);
            return withPayloads(out, mine);
        });
    }

    /** A session's events with prompts, replies, tool arguments and results resolved when payloads are shown. */
    private CompletionStage<JsonNode> transcript(String agentType, String sessionId) {
        return events(Replay.PersistenceIds.session(agentType, sessionId)).thenCompose(all -> {
            ObjectNode out = Json.object().put("agentType", agentType).put("sessionId", sessionId);
            out.set("events", all);
            return withPayloads(out, all);
        });
    }

    static final int PAYLOAD_LIMIT = 20_000;

    /**
     * Adds "payloads": every *Ref field in the events, looked up in the payload store. A ref the store no longer
     * has (its subject was erased) or never had maps to {"missing": true}. With payloads switched off, adds only
     * "payloadsShown": false.
     */
    private CompletionStage<JsonNode> withPayloads(ObjectNode out, JsonNode events) {
        out.put("payloadsShown", options.showPayloads());
        if (!options.showPayloads()) return CompletableFuture.completedFuture(out);
        java.util.Set<String> refs = new java.util.LinkedHashSet<>();
        collectRefs(events, refs, 0);
        if (refs.isEmpty()) {
            out.putObject("payloads");
            return CompletableFuture.completedFuture(out);
        }
        return runtime.services().payloads.getAll(refs).thenApply(found -> {
            ObjectNode p = out.putObject("payloads");
            for (String ref : refs) {
                JsonNode body = found.get(ref);
                if (body == null) p.putObject(ref).put("missing", true);
                else {
                    String text = Json.write(body);
                    p.set(ref, text.length() <= PAYLOAD_LIMIT ? body
                            : Json.object().put("truncated", true).put("text", text.substring(0, PAYLOAD_LIMIT)));
                }
            }
            return (JsonNode) out;
        });
    }

    private static void collectRefs(JsonNode n, java.util.Set<String> refs, int depth) {
        if (n == null || depth > 6) return;
        if (n.isArray()) for (JsonNode x : n) collectRefs(x, refs, depth + 1);
        else if (n.isObject()) {
            n.properties().forEach(f -> {
                // Whole model requests and workflow specs are large and not needed here.
                if (f.getKey().equals("requestRef") || f.getKey().equals("specRef")) return;
                if (f.getKey().endsWith("Ref") && f.getValue().isTextual() && !f.getValue().asText().isEmpty()) {
                    refs.add(f.getValue().asText());
                } else collectRefs(f.getValue(), refs, depth + 1);
            });
        }
    }

    private JsonNode replays() {
        ArrayNode a = Json.mapper().createArrayNode();
        List<ReplayReport> all = new ArrayList<>(runtime.replay().reports());
        java.util.Collections.reverse(all);
        for (ReplayReport r : all) {
            a.addObject().put("id", r.id()).put("mode", r.mode()).put("target", r.target()).put("model", r.model())
                    .put("matched", r.matched()).put("compared", r.compared()).put("diverged", r.diverged())
                    .put("startedAt", String.valueOf(r.startedAt()));
        }
        return a;
    }

    /** Body: {"target":"session","agentType":..,"sessionId":..} or {"target":"workflow","instanceId":..}, plus mode and model. */
    private CompletionStage<JsonNode> runReplay(String body) {
        JsonNode b = Json.parse(body);
        String model = b.path("model").asText("");
        ReplayOptions opts = model.isBlank() ? ReplayOptions.sameModel() : ReplayOptions.model(model);
        String prompt = b.path("promptVersion").asText("");
        if (!prompt.isBlank()) opts = opts.withPromptVersion(prompt);
        CompletionStage<ReplayReport> r;
        if ("workflow".equals(b.path("target").asText())) {
            r = runtime.replay().runReplayWorkflow(b.path("instanceId").asText(), opts);
        } else if ("run".equals(b.path("mode").asText())) {
            r = runtime.replay().runReplay(b.path("agentType").asText(), b.path("sessionId").asText(), opts);
        } else {
            r = runtime.replay().stepReplay(b.path("agentType").asText(), b.path("sessionId").asText(), opts);
        }
        return r.thenApply(Json::toJson);
    }

    /** People, agents and robots that can take work, with presence, open work and capabilities; and the schedules. */
    private CompletionStage<JsonNode> participants() {
        var svc = runtime.services();
        CompletableFuture<List<com.provenmap.durableagents.participant.Registration>> regs =
                runtime.directory().find(null, null).toCompletableFuture();
        CompletableFuture<List<com.provenmap.durableagents.robot.RobotView>> robots = runtime.robots().all().toCompletableFuture()
                .exceptionally(e -> List.of());
        List<CompletableFuture<JsonNode>> schedules = new ArrayList<>();
        for (com.provenmap.durableagents.trigger.Trigger t : svc.triggers.all()) {
            ObjectNode o = Json.object().put("name", t.name()).put("kind", t.kind().name())
                    .put("target", t.target().name().toLowerCase() + " " + t.targetName())
                    .put("on", t.kind() == com.provenmap.durableagents.trigger.Trigger.Kind.EVENT ? "event " + t.eventType()
                            : t.cron() != null ? "cron " + t.cron() : "every " + t.every());
            if (t.kind() == com.provenmap.durableagents.trigger.Trigger.Kind.SCHEDULE) {
                schedules.add(runtime.workflows().schedule(t.name()).toCompletableFuture().handle((st, err) -> {
                    if (st != null) {
                        o.put("runs", st.runs()).put("skipped", st.skipped());
                        if (st.next() != null) o.put("next", st.next().toString());
                        if (st.lastSlot() != null) o.put("last", st.lastSlot().toString());
                    }
                    return (JsonNode) o;
                }));
            } else {
                schedules.add(CompletableFuture.completedFuture(o));
            }
        }
        return regs.thenCombine(robots, (rs, rv) -> {
            ObjectNode out = Json.object().put("demoMode", options.demoMode());
            ArrayNode people = out.putArray("people");
            ArrayNode agents = out.putArray("agents");
            ArrayNode bots = out.putArray("robots");
            java.util.Map<String, com.provenmap.durableagents.robot.RobotView> views = new java.util.HashMap<>();
            for (var v : rv) views.put(v.id(), v);
            for (var r : rs) {
                var id = r.id();
                var p = runtime.directory().presence(id);
                ObjectNode o = Json.object().put("id", id.toString()).put("presence", p.state().name())
                        .put("open", runtime.directory().workload(id)).put("location", r.location());
                if (p.since() != null) o.put("since", p.since().toString());
                ArrayNode caps = o.putArray("capabilities");
                for (var c : r.capabilities()) {
                    caps.add(c.limits() == null || c.limits().isEmpty() ? c.name() : c.name() + " " + c.limits());
                }
                switch (id.kind()) {
                    case PERSON -> {
                        svc.people.find(id.id()).ifPresent(person -> o.put("name", person.displayName()));
                        var held = hub.openTasksOf(id.toString());
                        if (!held.isEmpty()) o.put("oldestTaskAt", held.get(0).openedAt().toString());
                        people.add(o);
                    }
                    case AGENT -> agents.add(o);
                    case ROBOT -> {
                        var v = views.get(id.id());
                        if (v != null) {
                            o.put("online", v.online()).put("stale", v.stale()).put("task", v.taskId())
                                    .put("taskStatus", v.taskStatus()).put("reports", v.reports());
                            if (v.stateAt() != null) o.put("stateAt", v.stateAt().toString());
                            o.set("state", v.state());
                        }
                        bots.add(o);
                    }
                }
            }
            return out;
        }).thenCompose(out -> CompletableFuture.allOf(schedules.toArray(CompletableFuture[]::new)).thenApply(v -> {
            ArrayNode a = out.putArray("triggers");
            for (var f : schedules) a.add(f.join());
            return (JsonNode) out;
        }));
    }

    // ------------------------------------------------------------------------------------------- failover

    /**
     * Entities that moved node since the viewer started, and what the journal says about them: steps finished
     * twice (should be none), and model calls that were in flight on the stopped node and so were made again.
     */
    private CompletionStage<JsonNode> failover() {
        List<ActivityHub.Move> moves = hub.moves();
        ObjectNode out = Json.object();
        ArrayNode list = out.putArray("moves");
        int inFlight = 0;
        java.util.Set<String> movedWorkflows = new java.util.LinkedHashSet<>();
        for (ActivityHub.Move m : moves) {
            list.addObject().put("entityType", m.entityType()).put("entityId", m.entityId()).put("from", m.from())
                    .put("to", m.to()).put("at", m.at().toString()).put("lastKind", m.lastKind())
                    .put("resumedAt", m.lastNodeId()).put("state", m.state());
            if ("session".equals(m.entityType()) && "ModelCallStarted".equals(m.lastKind())) inFlight++;
            if ("workflow".equals(m.entityType())) movedWorkflows.add(m.entityId());
        }
        out.put("modelCallsMadeAgain", inFlight).put("moved", moves.size());
        List<CompletableFuture<Integer>> redone = new ArrayList<>();
        int n = 0;
        for (String id : movedWorkflows) {
            if (n++ >= 200) break;
            redone.add(events(Replay.PersistenceIds.workflow(id)).thenApply(evs -> {
                Map<String, Integer> finished = new java.util.HashMap<>();
                for (JsonNode e : evs) {
                    if ("StepFinished".equals(e.path("type").asText())) finished.merge(e.path("stepKey").asText(), 1, Integer::sum);
                }
                int r = 0;
                for (int c : finished.values()) if (c > 1) r += c - 1;
                return r;
            }).toCompletableFuture().exceptionally(e -> 0));
        }
        return CompletableFuture.allOf(redone.toArray(CompletableFuture[]::new)).thenApply(v -> {
            out.put("stepsRedone", redone.stream().mapToInt(CompletableFuture::join).sum())
                    .put("workflowsChecked", redone.size());
            return out;
        });
    }

    /** One entity's moves, without reading the journal: the workflow view marks the step it resumed. */
    private JsonNode movesOf(String entityType, String entityId) {
        ArrayNode a = Json.mapper().createArrayNode();
        for (ActivityHub.Move m : hub.moves()) {
            if (!m.entityType().equals(entityType) || !m.entityId().equals(entityId)) continue;
            a.addObject().put("from", m.from()).put("to", m.to()).put("at", m.at().toString()).put("lastKind", m.lastKind());
        }
        return a;
    }

    // ------------------------------------------------------------------------------------------- work map

    /** Who may work with whom, from what is registered, so the map is complete before any work moves. */
    private CompletionStage<JsonNode> topology() {
        java.util.Set<String> ids = new java.util.LinkedHashSet<>(controls.workflows());
        for (var t : runtime.services().triggers.all()) {
            if (t.target() == com.provenmap.durableagents.trigger.Trigger.Target.WORKFLOW) ids.add(t.targetName());
        }
        ids.addAll(hub.workflowTypes());
        return Topology.of(runtime, ids).thenApply(map -> {
            for (JsonNode n : map.path("nodes")) {
                String icon = controls.agentIcons().get(n.path("label").asText());
                if (icon != null && "agent".equals(n.path("kind").asText())) ((ObjectNode) n).put("icon", icon);
            }
            return map;
        });
    }

    private JsonNode starts() {
        ArrayNode a = Json.mapper().createArrayNode();
        if (!options.demoMode()) return a;
        for (DemoControls.Start s : controls.starts()) {
            a.addObject().put("name", s.name()).put("label", s.label()).put("caption", s.caption())
                    .put("description", s.description());
        }
        return a;
    }

    private Route startWork(String body) {
        if (!options.demoMode()) return complete(StatusCodes.FORBIDDEN, "Demo mode is off");
        String name = Json.parse(body).path("name").asText("");
        if (controls.starts().stream().noneMatch(s -> s.name().equals(name))) {
            return complete(StatusCodes.NOT_FOUND, "Nothing to start called " + name);
        }
        return jsonAsync(controls.start(name).thenApply(s -> Json.object().put("note", s.note())
                .put("entityType", s.entityType()).put("entityId", s.entityId())));
    }

    /** Tasks waiting for a person, oldest first, with their details when payloads are shown. Demo mode only. */
    private CompletionStage<JsonNode> openTasks() {
        ArrayNode a = Json.mapper().createArrayNode();
        if (!options.demoMode()) return CompletableFuture.completedFuture(a);
        return runtime.tasks().pending(null).thenApply(list -> {
            for (var p : list) {
                var t = p.task();
                if (t.assignee() != null && t.assignee().kind() != com.provenmap.durableagents.participant.ParticipantId.Kind.PERSON) continue;
                ObjectNode o = a.addObject().put("taskId", t.taskId()).put("kind", t.kind().name()).put("title", t.title())
                        .put("role", t.role()).put("assignee", t.assignee() == null ? null : t.assignee().toString());
                if (t.deadline() != null) o.put("deadline", t.deadline().toString());
                if (options.showPayloads() && p.details() != null) o.set("details", p.details());
            }
            return (JsonNode) a;
        });
    }

    /** Whether this page may answer tasks: demo mode, and the application asked for it. */
    private boolean answersTasks() {
        return options.demoMode() && controls.answersTasks();
    }

    /**
     * Whoever is at the screen approves or rejects a task, in the name of the person holding it: only they may
     * decide it. The note says where the decision really came from.
     */
    private Route decide(String body) {
        if (!answersTasks()) return complete(StatusCodes.FORBIDDEN, "Answering tasks from the viewer is off; use the console");
        JsonNode b = Json.parse(body);
        String taskId = b.path("taskId").asText("");
        if (!b.path("approve").isBoolean()) return complete(StatusCodes.BAD_REQUEST, "approve must be true or false");
        try {
            com.provenmap.durableagents.inbox.TaskIds.parse(taskId);
        } catch (IllegalArgumentException e) {
            return complete(StatusCodes.BAD_REQUEST, e.getMessage());
        }
        boolean approve = b.path("approve").asBoolean();
        return jsonAsync(runtime.tasks().get(taskId).thenCompose(st -> {
            var t = st.task();
            if (t == null || !st.open()) return note(false, "That task is no longer open");
            if (t.kind() != com.provenmap.durableagents.inbox.HumanTask.Kind.APPROVAL && t.kind() != com.provenmap.durableagents.inbox.HumanTask.Kind.WORKFLOW_TASK) {
                return note(false, "Answer this kind of task in the console");
            }
            if (t.assignee() != null && t.assignee().kind() != com.provenmap.durableagents.participant.ParticipantId.Kind.PERSON) {
                return note(false, "This task is with " + t.assignee());
            }
            String by = t.assignee() == null ? "dev-viewer" : t.assignee().toString();
            log.warn("Dev viewer: {} {} by {} (demo mode)", approve ? "approved" : "rejected", taskId, by);
            return runtime.tasks().decide(taskId, approve
                    ? new com.provenmap.durableagents.approval.Decision(com.provenmap.durableagents.approval.Decision.Kind.APPROVE, null, "Approved in the dev viewer", by)
                    : com.provenmap.durableagents.approval.Decision.reject("Rejected in the dev viewer", by))
                    .thenCompose(r -> note(r.accepted(), r.message()));
        }));
    }

    private static CompletionStage<JsonNode> note(boolean done, String message) {
        return CompletableFuture.completedFuture(Json.object().put("done", done).put("message", message));
    }

    // ------------------------------------------------------------------------------------------- scenario panel

    private Route traffic(String body) {
        if (!options.demoMode()) return complete(StatusCodes.FORBIDDEN, "Demo mode is off");
        double perMinute = Json.parse(body).path("perMinute").asDouble(-1);
        if (perMinute <= 0 || perMinute > 600) return complete(StatusCodes.BAD_REQUEST, "perMinute must be between 0 and 600");
        try {
            controls.setTrafficPerMinute(perMinute);
        } catch (UnsupportedOperationException e) {
            return complete(StatusCodes.NOT_IMPLEMENTED, e.getMessage());
        }
        log.warn("Dev viewer: traffic set to {} a minute (demo mode)", perMinute);
        return json(Json.object().put("perMinute", controls.trafficPerMinute()));
    }

    /** The viewer's own moves, then the application's. */
    private JsonNode scenarios() {
        ArrayNode a = Json.mapper().createArrayNode();
        a.addObject().put("name", "out-of-budget").put("label", "Run an agent out of budget")
                .put("caption", "Sets the busiest agent's daily budget, through the policy, to a few model calls' worth "
                        + "(" + DEMO_DAILY_SPEND + "). Within seconds its turns stop with a budget error, and its bar on the "
                        + "floor fills and turns red. The runtime counts a daily budget from when one is set. "
                        + "Restore the budget to carry on.");
        a.addObject().put("name", "restore-budget").put("label", "Restore the budget")
                .put("caption", "Removes the policy's daily budget, so the agent's own budget applies again.");
        a.addObject().put("name", "replay").put("label", "Replay a session with another model")
                .put("caption", "Replays the busiest agent's latest finished session"
                        + (controls.replayModel() == null ? " against the same model" : " against " + controls.replayModel())
                        + ". No tool is called and nothing is written to the journal. The report opens in Replay.");
        for (DemoControls.Scenario sc : controls.scenarios()) {
            a.addObject().put("name", sc.name()).put("label", sc.label()).put("caption", sc.caption());
        }
        return a;
    }

    private CompletionStage<JsonNode> scenario(String body) {
        if (!options.demoMode()) return CompletableFuture.failedFuture(new IllegalStateException("Demo mode is off"));
        String name = Json.parse(body).path("name").asText("");
        String busiest = busiestAgent();
        switch (name) {
            case "out-of-budget", "restore-budget" -> {
                if (busiest == null) return note("No agent has made a model call yet");
                com.provenmap.durableagents.agent.Budget b = "restore-budget".equals(name) ? null
                        : com.provenmap.durableagents.agent.Budget.unlimited().perDay(0, DEMO_DAILY_SPEND);
                if (!GovernanceDemo.installed(runtime)) {
                    return note("This scenario changes the policy, so it needs the governance module: add "
                            + ".extension(Governance.extension()) to the runtime's builder");
                }
                return GovernanceDemo.setBudget(runtime, busiest, b, "Dev viewer scenario: " + name)
                        .thenApply(o -> (JsonNode) Json.object().put("note", (o.done()
                                ? ("out-of-budget".equals(name) ? busiest + "'s daily budget is now " + DEMO_DAILY_SPEND
                                        : busiest + "'s policy budget is removed")
                                : "Not done: " + o.message())).put("agent", busiest));
            }
            case "replay" -> {
                if (busiest == null) return note("No agent has made a model call yet");
                String session = hub.latestFinishedSession(busiest);
                if (session == null) return note("No finished session of " + busiest + " yet");
                return runtime.replay().stepReplay(busiest, session,
                                new com.provenmap.durableagents.replay.ReplayOptions(controls.replayModel(), null, null, null))
                        .thenApply(r -> (JsonNode) Json.object().put("note", "Replayed " + busiest + " session " + session
                                + ": " + r.matched() + " of " + r.compared() + " steps match").put("report", r.id()));
            }
            default -> {
                return controls.run(name).thenApply(n -> (JsonNode) Json.object().put("note", n));
            }
        }
    }

    static final String DEMO_DAILY_SPEND = "0.0004";

    private static CompletionStage<JsonNode> note(String text) {
        return CompletableFuture.completedFuture(Json.object().put("note", text));
    }

    private String busiestAgent() {
        String best = null;
        double most = -1;
        for (String type : runtime.registry().types()) {
            double t = hub.agentToday(type)[0];
            if (t > most) { most = t; best = type; }
        }
        return most > 0 ? best : null;
    }

    /** "1m", "5m" or "15m"; anything else is five minutes. */
    static Duration window(String w) {
        return switch (w) {
            case "1m" -> Duration.ofMinutes(1);
            case "15m" -> Duration.ofMinutes(15);
            default -> Duration.ofMinutes(5);
        };
    }

    /**
     * Each agent type: its latest version and the version in use, paused or not, tokens and spend today against its
     * daily budget, and the tasks its sessions have open. Also the average model cost per instance by workflow type.
     */
    private CompletionStage<JsonNode> agents() {
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        Map<String, Integer> open = hub.openTasksByAgent();
        List<CompletableFuture<JsonNode>> rows = new ArrayList<>();
        for (String type : new java.util.TreeSet<>(runtime.registry().types())) {
            var def = runtime.registry().latest(type).orElse(null);
            if (def == null) continue;
            var budget = runtime.services().budgetFor(def);
            ObjectNode o = Json.object().put("type", type).put("latestVersion", def.version())
                    .put("openTasks", open.getOrDefault(type, 0))
                    .put("dailyTokenBudget", budget.maxTokensPerDay())
                    .put("dailySpendBudget", budget.maxSpendPerDay() == null ? null : budget.maxSpendPerDay().toPlainString());
            var status = runtime.agents().status(type).toCompletableFuture().handle((st, err) -> {
                if (st != null) o.put("paused", st.paused()).put("activeVersion", st.activeVersion());
                return o;
            });
            // The runtime keeps a daily total only for agents with a daily limit; for the others, the hub's count.
            CompletableFuture<ObjectNode> usage;
            if (budget.hasDailyLimit()) {
                usage = runtime.agents().dailyUsage(type, today).toCompletableFuture().handle((u, err) -> {
                    if (u != null) o.put("tokensToday", u.tokens()).put("spendToday", u.spend() == null ? "0" : u.spend().toPlainString())
                            .put("usageFrom", "daily budget");
                    return o;
                });
            } else {
                double[] v = hub.agentToday(type);
                o.put("tokensToday", (long) v[0]).put("spendToday", java.math.BigDecimal.valueOf(v[1]).toPlainString())
                        .put("usageFrom", "viewer, since it started");
                usage = CompletableFuture.completedFuture(o);
            }
            rows.add(status.thenCombine(usage, (a, b) -> (JsonNode) o));
        }
        return CompletableFuture.allOf(rows.toArray(CompletableFuture[]::new)).thenApply(v -> {
            ObjectNode out = Json.object().put("day", today.toString());
            ArrayNode a = out.putArray("agents");
            for (var f : rows) a.add(f.join());
            out.set("workflows", hub.workflowCostsJson());
            return out;
        });
    }

    private Route robotFault(String body) {
        if (!options.demoMode()) return complete(StatusCodes.FORBIDDEN, "Demo mode is off");
        String id = Json.parse(body).path("robotId").asText("");
        return com.provenmap.durableagents.robot.SimulatedFleet.withRobot(id).map(f -> {
            f.faultNext(id);
            log.warn("Dev viewer: robot {} will fault on its current or next task (demo mode)", id);
            return complete(StatusCodes.ACCEPTED);
        }).orElseGet(() -> complete(StatusCodes.NOT_FOUND, "No simulated robot " + id));
    }

    private Route robotConnection(String body) {
        if (!options.demoMode()) return complete(StatusCodes.FORBIDDEN, "Demo mode is off");
        JsonNode b = Json.parse(body);
        String id = b.path("robotId").asText("");
        boolean online = b.path("online").asBoolean(true);
        return com.provenmap.durableagents.robot.SimulatedFleet.withRobot(id).map(f -> {
            if (online) f.comeOnline(id);
            else f.goOffline(id);
            return complete(StatusCodes.ACCEPTED);
        }).orElseGet(() -> complete(StatusCodes.NOT_FOUND, "No simulated robot " + id));
    }

    private Route stopNode(String body) {
        if (!options.demoMode()) return complete(StatusCodes.FORBIDDEN, "Demo mode is off");
        String address = Json.parse(body).path("address").asText("");
        if (address.equals(Cluster.get(system).selfMember().address().toString())) {
            return complete(StatusCodes.BAD_REQUEST, "The viewer cannot stop the node it runs on");
        }
        CompletionStage<HttpResponse> done = AskPattern.<Receptionist.Command, Receptionist.Listing>ask(system.receptionist(),
                        replyTo -> Receptionist.find(DemoNode.KEY, replyTo), Duration.ofSeconds(3), system.scheduler())
                .thenApply(listing -> {
                    for (var ref : listing.getServiceInstances(DemoNode.KEY)) {
                        if (ref.path().address().toString().equals(address)) {
                            ref.tell(new DemoNode.Halt(Cluster.get(system).selfMember().address().toString()));
                            log.warn("Dev viewer: asked node {} to halt (demo mode)", address);
                            return HttpResponse.create().withStatus(StatusCodes.ACCEPTED);
                        }
                    }
                    return HttpResponse.create().withStatus(StatusCodes.NOT_FOUND)
                            .withEntity("No demo agent on " + address + "; start that node in demo mode");
                });
        return completeWithFuture(done);
    }

    // ------------------------------------------------------------------------------------------------

    private Route json(JsonNode body) {
        return complete(HttpResponse.create().withEntity(HttpEntities.create(ContentTypes.APPLICATION_JSON, Json.write(body))));
    }

    private Route jsonAsync(CompletionStage<JsonNode> body) {
        return completeWithFuture(body.handle((b, err) -> {
            if (err != null) {
                Throwable e = err.getCause() != null ? err.getCause() : err;
                return HttpResponse.create().withStatus(StatusCodes.INTERNAL_SERVER_ERROR)
                        .withEntity(HttpEntities.create(ContentTypes.APPLICATION_JSON,
                                Json.write(Json.object().put("error", String.valueOf(e.getMessage())))));
            }
            return HttpResponse.create().withEntity(HttpEntities.create(ContentTypes.APPLICATION_JSON, Json.write(b)));
        }));
    }

    private Route resource(String name, ContentType type) {
        try (InputStream in = DevViewer.class.getResourceAsStream("/com/provenmap/durableagents/viewer/" + name)) {
            if (in == null) return complete(StatusCodes.NOT_FOUND);
            // no-cache: a browser left open across a restart picks up the new page files.
            return complete(HttpResponse.create()
                    .addHeader(org.apache.pekko.http.javadsl.model.headers.RawHeader.create("Cache-Control", "no-cache"))
                    .withEntity(HttpEntities.create(type, in.readAllBytes())));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
