package com.provenmap.durableagents.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.activity.Activity;
import com.provenmap.durableagents.replay.JournalReader;
import com.provenmap.durableagents.replay.Replay;
import com.provenmap.durableagents.workflow.WorkflowStatus;
import org.apache.pekko.actor.typed.ActorRef;
import org.apache.pekko.actor.typed.javadsl.Behaviors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * What the console lists, held in memory on each console node: workflow instances and agent activity. It is
 * filled from the journal when the console starts (up to {@code maxInstances} instances) and kept current from the
 * cluster's activity feed. Open tasks and approvals are not copied here; they are read from the inboxes when asked.
 *
 * <p>This stands in for the query tables the plan describes (Postgres projections). It suits thousands of
 * instances, not millions.
 */
final class ConsoleReadModel {

    private static final Logger log = LoggerFactory.getLogger(ConsoleReadModel.class);
    private static final String WORKFLOW_PREFIX = Replay.PersistenceIds.workflow("");

    /** One workflow instance as the lists show it. */
    record Instance(String id, String workflowId, String status, String subjectId, String startedBy, Instant startedAt,
                    Instant lastAt, Instant finishedAt, String step, String failure) {
        Instance with(String status, Instant lastAt, Instant finishedAt, String step, String failure) {
            return new Instance(id, workflowId, status, subjectId, startedBy, startedAt, lastAt, finishedAt, step, failure);
        }
    }

    /** One finished or running turn, for an agent's recent turns. */
    record Turn(String agentType, String sessionId, String turnId, String status, Instant startedAt, Instant finishedAt,
                String failureKind, long tokens, String cost) {}

    /** Today's numbers for one agent type (UTC day). */
    private final java.util.LinkedHashSet<String> sessions = new java.util.LinkedHashSet<>();
    private final Map<String, Long> nodePolicy = new java.util.HashMap<>();
    private final Map<String, java.util.Set<String>> subjects = new java.util.HashMap<>();

    static final class AgentDay {
        LocalDate day = LocalDate.now(ZoneOffset.UTC);
        int turns;
        int failed;
        long tokens;
        java.math.BigDecimal spend = java.math.BigDecimal.ZERO;
        final Deque<Long> millis = new ArrayDeque<>();
        final Deque<Turn> recent = new ArrayDeque<>();
        String pausedBy;
        String pausedReason;

        void roll() {
            LocalDate today = LocalDate.now(ZoneOffset.UTC);
            if (!today.equals(day)) {
                day = today;
                turns = 0;
                failed = 0;
                tokens = 0;
                spend = java.math.BigDecimal.ZERO;
                millis.clear();
            }
        }

        long p95() {
            if (millis.isEmpty()) return -1;
            List<Long> s = new ArrayList<>(millis);
            s.sort(Comparator.naturalOrder());
            return s.get(Math.min(s.size() - 1, (int) Math.ceil(s.size() * 0.95) - 1));
        }
    }

    /** A change the console's pages may want to show: which list, and which item. */
    record Change(String topic, String id, String kind) {}

    private final DurableAgents runtime;
    private final Map<String, Instance> instances = new HashMap<>();
    private final Map<String, AgentDay> agents = new HashMap<>();
    private final Map<String, Turn> openTurns = new HashMap<>();
    /** Console claims on tasks waiting in a role's inbox: task id to who claimed it and when. */
    private final Map<String, Map.Entry<String, Instant>> claims = new HashMap<>();
    static final Duration CLAIM_LENGTH = Duration.ofMinutes(15);
    private final List<Consumer<Change>> listeners = new CopyOnWriteArrayList<>();
    private volatile boolean loaded;

    ConsoleReadModel(DurableAgents runtime) {
        this.runtime = runtime;
        ActorRef<Activity> ref = runtime.system().systemActorOf(Behaviors.receive(Activity.class)
                .onMessage(Activity.class, a -> {
                    on(a);
                    return Behaviors.same();
                }).build(), "durable-agents-console-read-model-" + java.util.UUID.randomUUID(),
                org.apache.pekko.actor.typed.Props.empty());
        runtime.activity().subscribe(ref);
    }

    /** Reads up to {@code max} workflow instances from the journal. Live notices that arrive meanwhile win. */
    CompletionStage<Integer> load(int max) {
        JournalReader journal = new JournalReader(runtime.system());
        return journal.persistenceIds(max * 4).thenCompose(ids -> {
            List<String> wanted = ids.stream().filter(i -> i.startsWith(WORKFLOW_PREFIX))
                    .map(i -> i.substring(WORKFLOW_PREFIX.length())).limit(max).toList();
            return loadStatuses(wanted, 0, 16);
        }).whenComplete((n, e) -> {
            loaded = true;
            if (e != null) log.warn("Console: could not read workflow instances from the journal: {}", e.toString());
            else log.info("Console: read {} workflow instances from the journal", n);
        });
    }

    private CompletionStage<Integer> loadStatuses(List<String> ids, int from, int batch) {
        if (from >= ids.size()) return CompletableFuture.completedFuture(ids.size());
        List<CompletableFuture<Void>> fs = new ArrayList<>();
        for (String id : ids.subList(from, Math.min(ids.size(), from + batch))) {
            fs.add(runtime.workflows().status(id).toCompletableFuture().thenAccept(this::put).exceptionally(e -> null));
        }
        return CompletableFuture.allOf(fs.toArray(CompletableFuture[]::new))
                .thenCompose(v -> loadStatuses(ids, from + batch, batch));
    }

    boolean loaded() {
        return loaded;
    }

    /** Takes a status read from the instance itself. */
    synchronized void put(WorkflowStatus s) {
        if (s == null || s.status() == WorkflowStatus.Status.NOT_STARTED) return;
        Instance old = instances.get(s.instanceId());
        String step = s.active() == null || s.active().isEmpty() ? null : s.active().get(0).stepKey();
        Instant last = s.finishedAt() != null ? s.finishedAt() : s.steps() == null || s.steps().isEmpty() ? s.startedAt()
                : s.steps().stream().map(x -> x.finishedAt() != null ? x.finishedAt() : x.startedAt())
                .filter(java.util.Objects::nonNull).max(Comparator.naturalOrder()).orElse(s.startedAt());
        Instance fresh = new Instance(s.instanceId(), s.workflowId(), s.status().name(),
                old != null ? old.subjectId() : null, s.startedBy(), s.startedAt(), last, s.finishedAt(), step,
                s.failure() == null ? null : (s.failureKind() == null ? "" : s.failureKind() + ": ") + s.failure());
        if (old != null && old.lastAt() != null && last != null && old.lastAt().isAfter(last)) return;
        instances.put(s.instanceId(), fresh);
    }

    void onChange(Consumer<Change> l) {
        listeners.add(l);
    }

    void offChange(Consumer<Change> l) {
        listeners.remove(l);
    }

    private void emit(String topic, String id, String kind) {
        Change c = new Change(topic, id, kind);
        for (Consumer<Change> l : listeners) {
            try {
                l.accept(c);
            } catch (RuntimeException e) {
                log.debug("Console change listener failed", e);
            }
        }
    }

    private void on(Activity a) {
        JsonNode d = a.data() == null ? com.provenmap.durableagents.json.Json.object() : a.data();
        switch (a.entityType()) {
            case "workflow" -> onWorkflow(a, d);
            case "session" -> onSession(a, d);
            case "inbox" -> {
                if ("TaskClosed".equals(a.kind())) synchronized (this) { claims.remove(a.entityId()); }
                emit("approvals", a.entityId(), a.kind());
            }
            case "console" -> {
                if ("Claimed".equals(a.kind())) {
                    synchronized (this) { claims.put(a.entityId(), Map.entry(d.path("by").asText(), a.at())); }
                    emit("approvals", a.entityId(), a.kind());
                }
            }
            case "agent" -> {
                String type = a.entityId();
                synchronized (this) {
                    AgentDay day = agents.computeIfAbsent(type, k -> new AgentDay());
                    if ("AgentPaused".equals(a.kind())) {
                        day.pausedBy = d.path("by").asText(null);
                        day.pausedReason = d.path("reason").asText(null);
                    } else if ("AgentResumed".equals(a.kind())) {
                        day.pausedBy = null;
                        day.pausedReason = null;
                    }
                }
                emit("agents", type, a.kind());
            }
            case "policy" -> {
                if ("PolicyApplied".equals(a.kind())) synchronized (this) { nodePolicy.put(a.entityId(), d.path("version").asLong()); }
                emit("policy", a.entityId(), a.kind());
            }
            case "audit" -> emit("audit", a.entityId(), a.kind());
            case "participant", "robot", "trigger" -> emit("participants", a.entityId(), a.kind());
            default -> { }
        }
    }

    private void onWorkflow(Activity a, JsonNode d) {
        String id = a.entityId();
        boolean changed = true;
        synchronized (this) {
            Instance old = instances.get(id);
            switch (a.kind()) {
                case "WorkflowStarted" -> instances.put(id, new Instance(id, d.path("workflowId").asText(null), "RUNNING",
                        d.path("subjectId").asText(null), d.path("startedBy").asText(null), a.at(), a.at(), null, null, null));
                case "StepStarted" -> {
                    if (old != null) instances.put(id, old.with(old.status().equals("FAILED") ? "RUNNING" : old.status(),
                            a.at(), old.finishedAt(), d.path("stepKey").asText(null), old.failure()));
                }
                case "StepFinished", "StepFailed", "TaskAssigned", "StepRetrying" -> {
                    if (old != null) instances.put(id, old.with(old.status(), a.at(), old.finishedAt(), old.step(), old.failure()));
                }
                case "WorkflowCompleted", "WorkflowFailed", "WorkflowCancelled" -> {
                    String status = d.path("status").asText(a.kind().substring("Workflow".length()).toUpperCase());
                    String failure = d.path("failureKind").isNull() ? null : d.path("failureKind").asText(null);
                    if (old != null) instances.put(id, old.with(status, a.at(), a.at(), null, failure));
                    else instances.put(id, new Instance(id, d.path("workflowId").asText(null), status, null, null, null,
                            a.at(), a.at(), null, failure));
                }
                case "WorkflowCompensating" -> {
                    if (old != null) instances.put(id, old.with("COMPENSATING", a.at(), null, old.step(), old.failure()));
                }
                default -> changed = false;
            }
        }
        if (changed) emit("workflows", id, a.kind());
    }

    private void onSession(Activity a, JsonNode d) {
        int bar = a.entityId().indexOf('|');
        if (bar < 0) return;
        synchronized (this) {
            if (sessions.size() < 20_000) sessions.add(a.entityId());
        }
        String type = a.entityId().substring(0, bar);
        String sid = a.entityId().substring(bar + 1);
        String turnId = d.path("turnId").asText(null);
        boolean changed = false;
        synchronized (this) {
            AgentDay day = agents.computeIfAbsent(type, k -> new AgentDay());
            day.roll();
            switch (a.kind()) {
                case "TurnStarted" -> {
                    String subject = d.path("subjectId").asText(null);
                    if (subject != null && !subject.isBlank() && subjects.size() < 50_000) {
                        subjects.computeIfAbsent(subject, k -> new java.util.LinkedHashSet<>()).add(a.entityId());
                    }
                    openTurns.put(a.entityId() + "/" + turnId, new Turn(type, sid, turnId, "running", a.at(), null, null, 0, null));
                    changed = true;
                }
                case "TurnCompleted", "TurnFailed", "TurnCancelled", "TurnEnded" -> {
                    Turn open = openTurns.remove(a.entityId() + "/" + turnId);
                    Instant started = open == null ? null : open.startedAt();
                    String status = switch (a.kind()) {
                        case "TurnCompleted" -> "completed";
                        case "TurnFailed" -> "failed";
                        case "TurnCancelled" -> "cancelled";
                        default -> "handed off";
                    };
                    long tokens = d.path("inputTokens").asLong() + d.path("outputTokens").asLong();
                    Turn t = new Turn(type, sid, turnId, status, started, a.at(),
                            d.path("failureKind").isNull() ? null : d.path("failureKind").asText(null), tokens,
                            d.path("cost").asText(null));
                    day.turns++;
                    day.tokens += tokens;
                    try {
                        if (t.cost() != null && !t.cost().isBlank()) day.spend = day.spend.add(new java.math.BigDecimal(t.cost()));
                    } catch (NumberFormatException ignored) { }
                    if ("failed".equals(status)) day.failed++;
                    if (started != null) {
                        day.millis.addLast(Duration.between(started, a.at()).toMillis());
                        while (day.millis.size() > 1000) day.millis.removeFirst();
                    }
                    day.recent.addFirst(t);
                    while (day.recent.size() > 50) day.recent.removeLast();
                    changed = true;
                }
                default -> { }
            }
        }
        if (changed) emit("agents", type, a.kind());
    }

    // ------------------------------------------------------------------------------------------- reading

    /** Session entity ids ({@code agentType|sessionId}) seen since this node started; for policy previews. */
    synchronized List<String> sessionsSeen() {
        return new ArrayList<>(sessions);
    }

    /** Sessions ({@code agentType|sessionId}) that had a turn about this data subject since this node started. */
    synchronized List<String> sessionsOf(String subjectId) {
        var s = subjects.get(subjectId);
        return s == null ? List.of() : new ArrayList<>(s);
    }

    /** The policy version each node said it applied, by node address. */
    synchronized Map<String, Long> nodePolicy() {
        return new java.util.TreeMap<>(nodePolicy);
    }

    /** Who claimed a task in the console, if the claim is less than 15 minutes old. */
    synchronized String claimOf(String taskId) {
        var c = claims.get(taskId);
        if (c == null) return null;
        if (c.getValue().plus(CLAIM_LENGTH).isBefore(Instant.now())) {
            claims.remove(taskId);
            return null;
        }
        return c.getKey();
    }

    synchronized List<Instance> instances() {
        return new ArrayList<>(instances.values());
    }

    synchronized Instance instance(String id) {
        return instances.get(id);
    }

    synchronized AgentDay agent(String type) {
        AgentDay d = agents.computeIfAbsent(type, k -> new AgentDay());
        d.roll();
        return d;
    }

    synchronized List<Turn> recentTurns(String type) {
        AgentDay d = agents.get(type);
        List<Turn> out = new ArrayList<>();
        for (Turn t : openTurns.values()) if (t.agentType().equals(type)) out.add(t);
        if (d != null) out.addAll(d.recent);
        return out;
    }

    /** Running instances with no progress for {@code quiet}: stuck, as the home page counts them. */
    synchronized List<Instance> stuck(Duration quiet) {
        Instant cutoff = Instant.now().minus(quiet);
        return instances.values().stream()
                .filter(i -> "RUNNING".equals(i.status()) && i.lastAt() != null && i.lastAt().isBefore(cutoff))
                .sorted(Comparator.comparing(Instance::lastAt)).toList();
    }

    synchronized List<Instance> failedSince(Instant since) {
        return instances.values().stream()
                .filter(i -> "FAILED".equals(i.status()) && i.finishedAt() != null && i.finishedAt().isAfter(since))
                .sorted(Comparator.comparing(Instance::finishedAt).reversed()).toList();
    }

    static <T> List<T> page(Collection<T> all, int offset, int limit) {
        List<T> l = new ArrayList<>(all);
        if (offset >= l.size()) return List.of();
        return l.subList(offset, Math.min(l.size(), offset + limit));
    }
}
