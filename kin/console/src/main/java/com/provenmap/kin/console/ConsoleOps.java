package com.provenmap.kin.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.kin.governance.AuditEntry;
import com.provenmap.kin.governance.AuditQuery;
import com.provenmap.kin.governance.ConsoleRole;
import com.provenmap.kin.governance.ControlAction;
import com.provenmap.kin.governance.NotAllowedException;
import com.provenmap.kin.governance.Policy;
import com.provenmap.kin.governance.Principal;
import com.provenmap.kin.governance.Scope;
import com.provenmap.kin.governance.Target;
import com.provenmap.kin.inbox.PendingTask;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.participant.ParticipantId;
import com.provenmap.kin.workflow.internal.SpecEntity;
import org.apache.pekko.http.javadsl.model.ContentTypes;
import org.apache.pekko.http.javadsl.model.HttpEntities;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.javadsl.model.headers.RawHeader;
import org.apache.pekko.http.javadsl.server.AllDirectives;
import org.apache.pekko.http.javadsl.server.PathMatchers;
import org.apache.pekko.http.javadsl.server.Route;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/** Workflows, participants, audit and erasure. */
final class ConsoleOps extends AllDirectives {

    private static final String SPEC_PREFIX = SpecEntity.TYPE_KEY.name() + "|";

    private final ConsoleApi api;
    private final Console console;

    ConsoleOps(ConsoleApi api) {
        this.api = api;
        this.console = api.console;
    }

    private Route async(Supplier<CompletionStage<JsonNode>> body) {
        return console.jsonAsync(ConsolePolicies.safe(body));
    }

    Route routes(ConsoleApi.Caller c) {
        Principal p = c.principal();
        return concat(
                pathPrefix("workflows", () -> workflowRoutes(p)),
                // Beside "workflows" and not under it, where it would hide a workflow with this id.
                path("workflow-parts", () -> get(() -> async(() -> workflowParts(p)))),
                pathPrefix("instances", () -> instanceRoutes(p)),
                path(PathMatchers.segment("tasks").slash(PathMatchers.segment()).slash("reassign"),
                        taskId -> post(() -> api.body(b -> async(() -> reassign(p, taskId, b))))),
                pathPrefix("participants", () -> participantRoutes(p)),
                path("audit", () -> get(() -> parameterMap(q -> async(() -> audit(p, q).thenApply(l -> auditJson(l, c.payloads())))))),
                path("audit.csv", () -> get(() -> parameterMap(q -> csv(api.gov.exportAudit(p, query(q)), c.payloads())))),
                pathPrefix("subjects", () -> subjectRoutes(p)));
    }

    private Route workflowRoutes(Principal p) {
        Route list = pathEnd(() -> get(() -> async(() -> workflows(p))));
        Route check = path("validate", () -> post(() -> api.body(b -> async(() -> validate(p, b)))));
        Route publish = path("publish", () -> post(() -> api.body(b -> async(() -> ConsoleApi.outcome(
                api.gov.publishWorkflow(p, b.path("spec"), ConsoleApi.text(b, "reason")))))));
        Route one = path(PathMatchers.segment(), id -> get(() -> parameterOptional("version",
                v -> async(() -> spec(p, id, v.map(Integer::parseInt).orElse(null))))));
        return concat(list, check, publish, one);
    }

    private Route instanceRoutes(Principal p) {
        Route list = pathEnd(() -> get(() -> parameterMap(q -> async(() -> instances(p, q)))));
        Route one = pathPrefix(PathMatchers.segment(), id -> concat(
                pathEnd(() -> get(() -> async(() -> instance(p, id)))),
                path("cancel", () -> post(() -> api.body(b -> async(() -> ConsoleApi.outcome(
                        api.gov.cancelWorkflow(p, id, ConsoleApi.text(b, "reason"))))))),
                path("retry", () -> post(() -> api.body(b -> async(() -> ConsoleApi.outcome(
                        api.gov.retryStep(p, id, ConsoleApi.required(b, "stepKey"), ConsoleApi.text(b, "reason"))))))),
                path("skip", () -> post(() -> api.body(b -> async(() -> ConsoleApi.outcome(
                        api.gov.skipStep(p, id, ConsoleApi.required(b, "stepKey"),
                                b.hasNonNull("output") ? b.get("output") : Json.object(), ConsoleApi.text(b, "reason")))))))));
        return concat(list, one);
    }

    private Route participantRoutes(Principal p) {
        Route list = pathEnd(() -> get(() -> async(() -> participants(p))));
        Route robots = path(PathMatchers.segment("robots").slash(PathMatchers.segment()).slash(PathMatchers.segment()),
                (id, act) -> post(() -> api.body(b -> async(() -> robot(p, id, act, b)))));
        Route triggers = path(PathMatchers.segment("triggers").slash(PathMatchers.segment()).slash(PathMatchers.segment()),
                (name, act) -> post(() -> api.body(b -> async(() -> trigger(p, name, act, b)))));
        return concat(list, robots, triggers);
    }

    private Route subjectRoutes(Principal p) {
        Route preview = path(PathMatchers.segment().slash("preview"), subject -> get(() -> async(() -> subjectPreview(p, subject))));
        Route erase = path(PathMatchers.segment().slash("erase"), subject -> post(() -> api.body(b -> async(() ->
                ConsoleApi.outcome(api.gov.erase(p, subject, String.valueOf(ConsoleApi.text(b, "confirmation")),
                        ConsoleApi.text(b, "reason")))))));
        return concat(preview, erase);
    }

    // ------------------------------------------------------------------------------------------- workflows

    private CompletionStage<SpecEntity.SpecReply> specReply(String id, Integer version) {
        var svc = api.runtime.services();
        return svc.sharding().entityRefFor(SpecEntity.TYPE_KEY, id)
                .<SpecEntity.SpecReply>ask(r -> new SpecEntity.Get(version, r), svc.askTimeout);
    }

    /** True when the principal may publish some workflow: a scope on an agent or a task role covers none. */
    private static boolean publishes(Principal p) {
        return p.grants().stream().anyMatch(g -> g.role().includes(ControlAction.PUBLISH_WORKFLOW.role())
                && (g.scope().kind() == Scope.Kind.ALL || g.scope().kind() == Scope.Kind.WORKFLOW));
    }

    private static void needsARole(Principal p) {
        if (!p.has(ConsoleRole.VIEWER)) throw new NotAllowedException(p.id() + " has no console role", true);
    }

    /**
     * Every published workflow the principal may see: from the journal where it can list ids, and from the instances
     * seen.
     */
    CompletionStage<JsonNode> workflows(Principal p) {
        needsARole(p);
        return api.journal.persistenceIds(20_000).thenCompose(ids -> {
            TreeSet<String> wf = new TreeSet<>();
            for (String id : ids) if (id.startsWith(SPEC_PREFIX)) wf.add(id.substring(SPEC_PREFIX.length()));
            for (var i : api.model.instances()) if (i.workflowId() != null) wf.add(i.workflowId());
            List<CompletableFuture<ObjectNode>> rows = new ArrayList<>();
            for (String id : wf) {
                if (!api.gov.may(p, ControlAction.VIEW, Target.workflow(id))) continue;
                rows.add(specReply(id, null).toCompletableFuture().handle((r, e) -> {
                    ObjectNode o = Json.object().put("id", id);
                    if (r != null && r.spec() != null) {
                        o.put("latest", r.latest()).put("name", r.spec().path("name").asText(null))
                                .put("description", r.spec().path("description").asText(null));
                    }
                    int running = 0, failed = 0, done = 0;
                    Instant day = Instant.now().minus(Duration.ofDays(1));
                    for (var i : api.model.instances()) {
                        if (!id.equals(i.workflowId())) continue;
                        if ("RUNNING".equals(i.status()) || "COMPENSATING".equals(i.status())) running++;
                        else if ("FAILED".equals(i.status()) && i.finishedAt() != null && i.finishedAt().isAfter(day)) failed++;
                        else if ("COMPLETED".equals(i.status()) && i.finishedAt() != null && i.finishedAt().isAfter(day)) done++;
                    }
                    return o.put("running", running).put("failed24h", failed).put("completed24h", done);
                }));
            }
            return CompletableFuture.allOf(rows.toArray(CompletableFuture[]::new)).thenApply(v -> {
                ObjectNode out = Json.object();
                ArrayNode a = out.putArray("workflows");
                rows.forEach(r -> a.add(r.join()));
                out.put("mayPublish", publishes(p));
                return out;
            });
        });
    }

    /** One version of a spec, the newest by default, with the version number before it for a diff. */
    CompletionStage<JsonNode> spec(Principal p, String id, Integer version) {
        if (!api.gov.may(p, ControlAction.VIEW, Target.workflow(id))) {
            throw new NotAllowedException("You may not view workflow " + id, true);
        }
        return specReply(id, version).thenCompose(r -> {
            if (r.spec() == null) throw new ConsoleApi.NotFound("Workflow " + id + (version == null ? " is not published" : " has no version " + version));
            ObjectNode out = Json.object().put("id", id).put("version", r.version()).put("latest", r.latest());
            out.set("spec", r.spec());
            out.put("mayPublish", api.gov.may(p, ControlAction.PUBLISH_WORKFLOW, Target.workflow(id)));
            if (r.version() <= 1) return CompletableFuture.completedFuture((JsonNode) out);
            return specReply(id, r.version() - 1).thenApply(prev -> {
                if (prev.spec() != null) out.set("previous", prev.spec());
                return (JsonNode) out;
            });
        });
    }

    /** Checks a spec as publishing would. For who may see everything, and who may publish this workflow. */
    CompletionStage<JsonNode> validate(Principal p, JsonNode b) {
        JsonNode spec = b.path("spec");
        String id = spec.path("id").asText("");
        if (!api.gov.may(p, ControlAction.PUBLISH_WORKFLOW, Target.workflow(id))
                && !api.gov.may(p, ControlAction.VIEW, Target.policy())) {
            throw new NotAllowedException("You may not check a spec of workflow " + id, true);
        }
        if (!spec.isObject()) throw new IllegalArgumentException("spec must be a JSON object");
        var v = api.runtime.workflows().validate(spec);
        ObjectNode out = Json.object().put("valid", v.valid());
        out.set("errors", Json.mapper().valueToTree(v.errors()));
        out.set("warnings", Json.mapper().valueToTree(v.warnings()));
        return CompletableFuture.completedFuture(out);
    }

    /**
     * What a step can use: the agents, tools, outside systems, abilities, approver roles and workflows this application
     * has. The step editor offers these as choices; {@code validate} still decides whether a spec is right.
     *
     * <p>For who may see everything, and who may publish a workflow. A publisher scoped to one workflow gets every
     * agent and tool, since a step of that workflow may use any of them, and only the workflows in their scope.
     */
    CompletionStage<JsonNode> workflowParts(Principal p) {
        if (!publishes(p) && !api.gov.may(p, ControlAction.VIEW, Target.policy())) {
            throw new NotAllowedException("Editing a workflow needs the policy admin role", true);
        }
        var svc = api.runtime.services();
        ObjectNode out = Json.object();
        TreeSet<String> roles = new TreeSet<>();
        Map<String, TreeSet<String>> kinds = new TreeMap<>();
        Map<String, TreeSet<String>> limits = new TreeMap<>();
        ArrayNode agents = out.putArray("agents");
        for (String type : new TreeSet<>(api.runtime.registry().types())) {
            var def = api.runtime.registry().latest(type).orElse(null);
            if (def == null) continue;
            ObjectNode a = agents.addObject().put("name", type).put("description", def.purpose());
            a.set("inputs", fields(def.inputSchema()));
            a.set("outputs", fields(def.outputSchema()));
            for (var grant : def.tools()) {
                if (grant.approval() == null) continue;
                if (grant.approval().role() != null) roles.add(grant.approval().role());
                if (grant.approval().escalateTo() != null) roles.add(grant.approval().escalateTo());
            }
            for (var cap : def.capabilities()) ability(cap, ParticipantId.Kind.AGENT, kinds, limits);
        }
        ArrayNode tools = out.putArray("tools");
        api.runtime.tools().descriptors().stream().sorted(Comparator.comparing(d -> d.name())).forEach(d -> {
            ObjectNode t = tools.addObject().put("name", d.name()).put("description", d.description()).put("readOnly", d.readOnly());
            t.set("inputs", fields(d.inputSchema()));
            t.set("outputs", fields(d.outputSchema()));
        });
        ArrayNode systems = out.putArray("systems");
        new TreeSet<>(svc.externalHandlers.keySet()).forEach(systems::add);
        ArrayNode roleList = out.putArray("roles");
        roles.forEach(roleList::add);
        var regs = api.runtime.directory().find(null, null).toCompletableFuture();
        var ids = api.journal.persistenceIds(20_000).toCompletableFuture();
        return regs.thenCombine(ids, (rs, all) -> {
            for (var r : rs) for (var cap : r.capabilities()) ability(cap, r.id().kind(), kinds, limits);
            ArrayNode abilities = out.putArray("capabilities");
            kinds.forEach((name, who) -> {
                ObjectNode c = abilities.addObject().put("name", name);
                ArrayNode k = c.putArray("kinds");
                who.forEach(k::add);
                ArrayNode l = c.putArray("limits");
                limits.get(name).forEach(l::add);
            });
            TreeSet<String> wf = new TreeSet<>();
            for (String id : all) if (id.startsWith(SPEC_PREFIX)) wf.add(id.substring(SPEC_PREFIX.length()));
            ArrayNode workflows = out.putArray("workflows");
            wf.stream().filter(id -> api.gov.may(p, ControlAction.VIEW, Target.workflow(id))).forEach(workflows::add);
            return out;
        });
    }

    private static void ability(com.provenmap.kin.participant.Capability cap, ParticipantId.Kind kind,
                                Map<String, TreeSet<String>> kinds, Map<String, TreeSet<String>> limits) {
        kinds.computeIfAbsent(cap.name(), k -> new TreeSet<>()).add(kind.word());
        TreeSet<String> names = limits.computeIfAbsent(cap.name(), k -> new TreeSet<>());
        if (cap.limits() != null) cap.limits().fieldNames().forEachRemaining(names::add);
    }

    /** The top-level fields of a JSON Schema: name, type, description and whether each is required. */
    private static ArrayNode fields(JsonNode schema) {
        ArrayNode out = Json.mapper().createArrayNode();
        if (schema == null) return out;
        TreeSet<String> required = new TreeSet<>();
        schema.path("required").forEach(r -> required.add(r.asText()));
        schema.path("properties").properties().forEach(f -> {
            ObjectNode o = out.addObject().put("name", f.getKey()).put("type", f.getValue().path("type").asText(null))
                    .put("required", required.contains(f.getKey()));
            if (f.getValue().hasNonNull("description")) o.put("description", f.getValue().get("description").asText());
        });
        return out;
    }

    /**
     * The instances the principal may see, by workflow, status, subject and age, newest activity first. At most
     * {@code limit} (200). One whose workflow is not known is in no scope but {@link Scope#all()}.
     */
    CompletionStage<JsonNode> instances(Principal p, Map<String, String> q) {
        needsARole(p);
        String workflow = blank(q.get("workflow"));
        String status = blank(q.get("status"));
        String subject = blank(q.get("subject"));
        String text = blank(q.get("q"));
        Duration olderThan = hours(q.get("olderThanHours"));
        Duration newerThan = hours(q.get("newerThanHours"));
        int limit = Math.max(1, Math.min(500, q.containsKey("limit") ? Integer.parseInt(q.get("limit")) : 200));
        Instant now = Instant.now();
        List<ConsoleReadModel.Instance> visible = api.model.instances().stream()
                .filter(i -> api.gov.may(p, ControlAction.VIEW, Target.instance(i.id(), i.workflowId()))).toList();
        List<ConsoleReadModel.Instance> all = visible.stream()
                .filter(i -> workflow == null || workflow.equals(i.workflowId()))
                .filter(i -> status == null || status.equalsIgnoreCase(i.status())
                        || ("STUCK".equalsIgnoreCase(status) && "RUNNING".equals(i.status()) && i.lastAt() != null
                        && i.lastAt().isBefore(now.minus(ConsoleApi.STUCK))))
                .filter(i -> subject == null || subject.equals(i.subjectId()))
                .filter(i -> text == null || i.id().toLowerCase(Locale.ROOT).contains(text.toLowerCase(Locale.ROOT)))
                .filter(i -> olderThan == null || (i.startedAt() != null && i.startedAt().isBefore(now.minus(olderThan))))
                .filter(i -> newerThan == null || (i.startedAt() != null && i.startedAt().isAfter(now.minus(newerThan))))
                .sorted(Comparator.comparing((ConsoleReadModel.Instance i) -> i.lastAt() == null ? Instant.EPOCH : i.lastAt()).reversed())
                .toList();
        ObjectNode out = Json.object().put("total", all.size()).put("readModelLoaded", api.model.loaded());
        ArrayNode a = out.putArray("instances");
        all.stream().limit(limit).forEach(i -> a.add(ConsoleApi.instanceJson(i)));
        TreeSet<String> wfs = new TreeSet<>();
        visible.forEach(i -> { if (i.workflowId() != null) wfs.add(i.workflowId()); });
        out.set("workflows", Json.mapper().valueToTree(wfs));
        return CompletableFuture.completedFuture(out);
    }

    /** One instance: its status and steps, the spec version it runs, and its open tasks; with what the caller may do. */
    CompletionStage<JsonNode> instance(Principal p, String id) {
        needsARole(p);
        var status = api.runtime.workflows().status(id).toCompletableFuture();
        var spec = api.runtime.workflows().specOf(id).toCompletableFuture().exceptionally(e -> null);
        var tasks = api.runtime.tasks().pending(null).toCompletableFuture().exceptionally(e -> List.of());
        return status.thenCombine(spec, (s, sp) -> {
            // Scope first, so that a scoped reader is not told which ids outside their scope exist.
            Target t = Target.instance(id, s == null ? null : s.workflowId());
            if (!api.gov.may(p, ControlAction.VIEW, t)) {
                throw new NotAllowedException("You may not view instance " + id, true);
            }
            if (s == null || s.status() == com.provenmap.kin.workflow.WorkflowStatus.Status.NOT_STARTED) {
                throw new ConsoleApi.NotFound("No workflow instance " + id);
            }
            ObjectNode out = Json.object();
            out.set("status", Json.toJson(s));
            if (sp != null) out.set("spec", sp);
            out.putObject("may").put("cancel", api.gov.may(p, ControlAction.CANCEL_WORKFLOW, t))
                    .put("retry", api.gov.may(p, ControlAction.RETRY_STEP, t))
                    .put("skip", api.gov.may(p, ControlAction.SKIP_STEP, t));
            var rm = api.model.instance(id);
            if (rm != null && rm.subjectId() != null) out.put("subjectId", rm.subjectId());
            return out;
        }).thenCombine(tasks, (out, list) -> {
            ArrayNode open = out.putArray("tasks");
            // Tasks are scoped by role, not by workflow.
            boolean reassign = api.gov.may(p, ControlAction.REASSIGN_TASK, Target.task(id, null, null));
            for (PendingTask pt : list) {
                var task = pt.task();
                if (!ofInstance(task.taskId(), id)) continue;
                reassign |= api.gov.may(p, ControlAction.REASSIGN_TASK, Target.task(task.taskId(), task.role(), null));
                open.addObject().put("taskId", task.taskId()).put("title", task.title()).put("role", task.role())
                        .put("kind", task.kind().name())
                        .put("assignee", task.assignee() == null ? null : task.assignee().toString())
                        .put("createdAt", task.createdAt() == null ? null : task.createdAt().toString())
                        .put("deadline", task.deadline() == null ? null : task.deadline().toString());
            }
            ((ObjectNode) out.get("may")).put("reassign", reassign);
            return (JsonNode) out;
        });
    }

    /** True for a task a step of this workflow instance opened; its id names the instance. */
    static boolean ofInstance(String taskId, String instanceId) {
        try {
            var parsed = com.provenmap.kin.inbox.TaskIds.parse(taskId);
            return parsed.target() == com.provenmap.kin.inbox.TaskIds.Target.WORKFLOW && parsed.entity().equals(instanceId);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    CompletionStage<JsonNode> reassign(Principal p, String taskId, JsonNode b) {
        String role = ConsoleApi.text(b, "role");
        String to = ConsoleApi.text(b, "to");
        if (role == null && to == null) throw new IllegalArgumentException("Say who takes the task: a role or a person");
        ParticipantId who = to == null ? null : to.contains(":") ? ParticipantId.parse(to) : ParticipantId.person(to);
        return ConsoleApi.outcome(api.gov.reassignTask(p, taskId, role, who, ConsoleApi.text(b, "reason")));
    }

    // ------------------------------------------------------------------------------------------- participants

    /** People with presence, capabilities and open tasks; robots with their last report; triggers with their next run. */
    CompletionStage<JsonNode> participants(Principal p) {
        if (!api.seesParticipants(p)) throw new NotAllowedException("People and robots need a role without a scope", true);
        var svc = api.runtime.services();
        Policy policy = api.gov.policyInForce();
        var regs = api.runtime.directory().find(null, null).toCompletableFuture();
        var robots = api.runtime.robots().all().toCompletableFuture().exceptionally(e -> List.of());
        var tasks = api.runtime.tasks().pending(null).toCompletableFuture().exceptionally(e -> List.of());
        List<CompletableFuture<ObjectNode>> triggers = new ArrayList<>();
        for (com.provenmap.kin.trigger.Trigger t : svc.triggers.all()) {
            ObjectNode o = Json.object().put("name", t.name()).put("kind", t.kind().name())
                    .put("target", t.target().name().toLowerCase(Locale.ROOT) + " " + t.targetName())
                    .put("on", t.kind() == com.provenmap.kin.trigger.Trigger.Kind.EVENT ? "event " + t.eventType()
                            : t.cron() != null ? "cron " + t.cron() : "every " + t.every())
                    .put("paused", policy.triggerPaused(t.name()));
            if (t.kind() == com.provenmap.kin.trigger.Trigger.Kind.SCHEDULE) {
                triggers.add(api.runtime.workflows().schedule(t.name()).toCompletableFuture().handle((st, e) -> {
                    if (st != null) {
                        o.put("runs", st.runs()).put("skipped", st.skipped());
                        if (st.next() != null) o.put("next", st.next().toString());
                        if (st.lastSlot() != null) o.put("last", st.lastSlot().toString());
                    }
                    return o;
                }));
            } else {
                triggers.add(CompletableFuture.completedFuture(o));
            }
        }
        return regs.thenCombine(robots, (rs, rv) -> Map.entry(rs, rv)).thenCombine(tasks, (pair, list) -> {
            ObjectNode out = Json.object();
            ArrayNode people = out.putArray("people");
            ArrayNode bots = out.putArray("robots");
            Map<String, com.provenmap.kin.robot.RobotView> views = new java.util.HashMap<>();
            for (var v : pair.getValue()) views.put(v.id(), v);
            for (var r : pair.getKey()) {
                var id = r.id();
                if (id.kind() == ParticipantId.Kind.AGENT) continue;
                var presence = api.runtime.directory().presence(id);
                ObjectNode o = Json.object().put("id", id.toString()).put("presence", presence.state().name())
                        .put("open", api.runtime.directory().workload(id)).put("location", r.location());
                if (presence.since() != null) o.put("since", presence.since().toString());
                ArrayNode caps = o.putArray("capabilities");
                for (var cap : r.capabilities()) {
                    caps.add(cap.limits() == null || cap.limits().isEmpty() ? cap.name() : cap.name() + " " + cap.limits());
                }
                if (id.kind() == ParticipantId.Kind.PERSON) {
                    svc.people.find(id.id()).ifPresent(person -> o.put("name", person.displayName()));
                    ArrayNode held = o.putArray("tasks");
                    for (PendingTask pt : list) {
                        if (pt.task().assignee() != null && pt.task().assignee().equals(id)) {
                            held.addObject().put("taskId", pt.task().taskId()).put("title", pt.task().title())
                                    .put("role", pt.task().role()).put("source", pt.task().source())
                                    .put("createdAt", pt.task().createdAt() == null ? null : pt.task().createdAt().toString());
                        }
                    }
                    people.add(o);
                } else {
                    var v = views.get(id.id());
                    o.put("paused", policy.robotPaused(id.id()));
                    if (v != null) {
                        o.put("type", v.type()).put("online", v.online()).put("stale", v.stale()).put("task", v.taskId())
                                .put("taskStatus", v.taskStatus()).put("reports", v.reports());
                        if (v.stateAt() != null) o.put("stateAt", v.stateAt().toString());
                        o.set("state", v.state());
                    }
                    bots.add(o);
                }
            }
            out.put("mayOperate", p.has(ConsoleRole.OPERATOR));
            return out;
        }).thenCompose(out -> CompletableFuture.allOf(triggers.toArray(CompletableFuture[]::new)).thenApply(v -> {
            ArrayNode a = out.putArray("triggers");
            triggers.forEach(t -> a.add(t.join()));
            return (JsonNode) out;
        }));
    }

    CompletionStage<JsonNode> robot(Principal p, String id, String act, JsonNode b) {
        String reason = ConsoleApi.text(b, "reason");
        return ConsoleApi.outcome(switch (act) {
            case "pause" -> api.gov.pauseRobot(p, id, reason);
            case "resume" -> api.gov.resumeRobot(p, id, reason);
            default -> throw new ConsoleApi.NotFound("No robot action " + act);
        });
    }

    CompletionStage<JsonNode> trigger(Principal p, String name, String act, JsonNode b) {
        String reason = ConsoleApi.text(b, "reason");
        return ConsoleApi.outcome(switch (act) {
            case "pause" -> api.gov.pauseTrigger(p, name, reason);
            case "resume" -> api.gov.resumeTrigger(p, name, reason);
            case "run" -> api.gov.runTriggerNow(p, name, reason);
            default -> throw new ConsoleApi.NotFound("No trigger action " + act);
        });
    }

    // ------------------------------------------------------------------------------------------- audit

    CompletionStage<List<AuditEntry>> audit(Principal p, Map<String, String> q) {
        return api.gov.audit(p, query(q));
    }

    private static AuditQuery query(Map<String, String> q) {
        Instant to = q.containsKey("to") ? day(q.get("to"), true) : Instant.now();
        Instant from = q.containsKey("from") ? day(q.get("from"), false) : to.minus(Duration.ofDays(7));
        int limit = Math.max(1, Math.min(5000, q.containsKey("limit") ? Integer.parseInt(q.get("limit")) : 200));
        return new AuditQuery(from, to, blank(q.get("by")), blank(q.get("action")),
                blank(q.get("targetKind")), blank(q.get("target")), blank(q.get("q")), limit);
    }

    /** The kinds of target whose state before and after is settings, and not about one customer's work. */
    private static final java.util.Set<String> SETTINGS = java.util.Set.of("policy", "agent", "workflow", "trigger", "robot");

    JsonNode auditJson(List<AuditEntry> entries, boolean payloads) {
        ObjectNode out = Json.object();
        ArrayNode list = out.putArray("entries");
        for (AuditEntry e : entries) {
            ObjectNode o = (ObjectNode) Json.toJson(e);
            if (!payloads && !SETTINGS.contains(String.valueOf(e.targetKind()))) o.remove(List.of("before", "after"));
            list.add(o);
        }
        ArrayNode actions = out.putArray("actions");
        for (ControlAction a : com.provenmap.kin.governance.Governance.actions()) actions.add(a.name());
        return out;
    }

    /** The audit entries as CSV, one row each, for a spreadsheet. */
    private Route csv(CompletionStage<List<AuditEntry>> entries, boolean payloads) {
        return completeWithFuture(entries.handle((list, err) -> {
            if (err != null) {
                Throwable e = err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
                return HttpResponse.create().withStatus(Console.statusOf(e)).withEntity(HttpEntities.create(
                        ContentTypes.TEXT_PLAIN_UTF8, String.valueOf(e.getMessage())));
            }
            StringBuilder sb = new StringBuilder("at,by,action,target_kind,target,outcome,reason,detail,before,after\r\n");
            for (AuditEntry e : list) {
                boolean states = payloads || SETTINGS.contains(String.valueOf(e.targetKind()));
                sb.append(cell(e.at() == null ? "" : e.at().toString())).append(',').append(cell(e.by())).append(',')
                        .append(cell(e.action())).append(',').append(cell(e.targetKind())).append(',').append(cell(e.target()))
                        .append(',').append(cell(e.outcome())).append(',').append(cell(e.reason())).append(',')
                        .append(cell(e.detail())).append(',').append(cell(!states || e.before() == null ? "" : Json.write(e.before())))
                        .append(',').append(cell(!states || e.after() == null ? "" : Json.write(e.after()))).append("\r\n");
            }
            return HttpResponse.create()
                    .addHeader(RawHeader.create("Content-Disposition", "attachment; filename=\"audit.csv\""))
                    .addHeader(RawHeader.create("Cache-Control", "no-store"))
                    .withEntity(HttpEntities.create(ContentTypes.TEXT_CSV_UTF8, sb.toString()));
        }));
    }

    /** A CSV cell. A cell a spreadsheet would read as a formula gets a leading quote mark. */
    static String cell(String s) {
        if (s == null) return "";
        if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0) s = "'" + s;
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return '"' + s.replace("\"", "\"\"") + '"';
        }
        return s;
    }

    // ------------------------------------------------------------------------------------------- data

    /** What erasing a subject would delete: payloads, and the sessions and instances that have them. */
    CompletionStage<JsonNode> subjectPreview(Principal p, String subject) {
        if (!api.gov.may(p, ControlAction.ERASE_SUBJECT, Target.subject(subject))) {
            throw new NotAllowedException("Erasing data needs the admin role", true);
        }
        return api.runtime.services().payloads.countSubject(subject).thenApply(n -> {
            ObjectNode out = Json.object().put("subjectId", subject).put("payloads", n);
            ArrayNode inst = out.putArray("instances");
            for (var i : api.model.instances()) {
                if (subject.equals(i.subjectId())) inst.addObject().put("id", i.id()).put("workflowId", i.workflowId()).put("status", i.status());
            }
            ArrayNode sess = out.putArray("sessions");
            for (String s : api.model.sessionsOf(subject)) sess.add(s);
            return out;
        });
    }

    // ------------------------------------------------------------------------------------------- helpers

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static Duration hours(String s) {
        if (blank(s) == null) return null;
        return Duration.ofMinutes(Math.round(Double.parseDouble(s) * 60));
    }

    /** A day (YYYY-MM-DD, UTC) or an instant; a day as the end of a range means the end of that day. */
    private static Instant day(String s, boolean end) {
        if (s.length() == 10) {
            Instant start = java.time.LocalDate.parse(s).atStartOfDay(java.time.ZoneOffset.UTC).toInstant();
            return end ? start.plus(Duration.ofDays(1)) : start;
        }
        return Instant.parse(s);
    }
}
