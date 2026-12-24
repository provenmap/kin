package com.provenmap.durableagents.replay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.agent.PromptTemplate;
import com.provenmap.durableagents.agent.internal.AgentSessionEntity;
import com.provenmap.durableagents.agent.internal.SessionEvent;
import com.provenmap.durableagents.agent.internal.SessionEvent.*;
import com.provenmap.durableagents.internal.Services;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ChatMessage;
import com.provenmap.durableagents.model.ModelGateway;
import com.provenmap.durableagents.model.ModelRequest;
import com.provenmap.durableagents.model.ModelResponse;
import com.provenmap.durableagents.model.Role;
import com.provenmap.durableagents.model.ToolCallRequest;
import com.provenmap.durableagents.workflow.GraphSpec;
import com.provenmap.durableagents.workflow.NodeSpec;
import com.provenmap.durableagents.workflow.internal.WorkflowEntity;
import com.provenmap.durableagents.workflow.internal.WorkflowEvent;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Replays recorded sessions and workflows against a new model or prompt. Replay reads the journal and the payload
 * store, asks the model, and writes a {@link ReplayReport}. It never persists events and never calls a tool.
 */
public final class Replay {

    private static final int REPORTS_KEPT = 50;
    private static final int MAX_RUN_CALLS = 20;

    private final Services svc;
    private final Deque<ReplayReport> reports = new ArrayDeque<>();
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "durable-agents-replay");
        t.setDaemon(true);
        return t;
    });
    private volatile JournalReader reader;

    public Replay(Services svc) {
        this.svc = svc;
    }

    /** Sends each recorded model call's input to the new model or prompt and compares the answers one by one. */
    public CompletionStage<ReplayReport> stepReplay(String agentType, String sessionId, ReplayOptions options) {
        return sessionEvents(agentType, sessionId).thenApplyAsync(events -> {
            Builder b = new Builder("STEP", "session:" + agentType + "/" + sessionId, options);
            stepReplay(events, options, b);
            return keep(b.build());
        }, executor);
    }

    /**
     * Re-runs each recorded turn from its first input. A tool call with the same arguments as the recording gets the
     * recorded result; at the first tool call that differs, the replay stops and reports where the runs diverged.
     */
    public CompletionStage<ReplayReport> runReplay(String agentType, String sessionId, ReplayOptions options) {
        return sessionEvents(agentType, sessionId).thenApplyAsync(events -> {
            Builder b = new Builder("RUN", "session:" + agentType + "/" + sessionId, options);
            for (TurnStarted ts : filter(events, TurnStarted.class)) {
                if (options.turnId() != null && !options.turnId().equals(ts.turnId())) continue;
                JsonNode out = runTurn(events, ts, options, b, "", agentType);
                if (b.diverged || out == null && b.notReplayable) break;
            }
            return keep(b.build());
        }, executor);
    }

    /**
     * Re-runs each agent step of a recorded workflow instance as in {@link #runReplay}, and checks whether the
     * decision that follows an agent step would choose a different path with the new output.
     */
    public CompletionStage<ReplayReport> runReplayWorkflow(String instanceId, ReplayOptions options) {
        return reader().events(PersistenceIds.workflow(instanceId)).thenComposeAsync(raw -> {
            List<WorkflowEvent> events = new ArrayList<>();
            for (Object o : raw) if (o instanceof WorkflowEvent e) events.add(e);
            WorkflowEvent.WorkflowStarted started = first(events, WorkflowEvent.WorkflowStarted.class);
            if (started == null) {
                return CompletableFuture.failedFuture(new IllegalArgumentException("No recorded workflow " + instanceId));
            }
            return svc.spec(started.workflowId(), started.version()).thenApplyAsync(spec ->
                    keep(replayWorkflow(instanceId, started, spec, events, options)), executor);
        }, executor);
    }

    public synchronized List<ReplayReport> reports() {
        return List.copyOf(reports);
    }

    public synchronized Optional<ReplayReport> report(String id) {
        return reports.stream().filter(r -> r.id().equals(id)).findFirst();
    }

    // ------------------------------------------------------------------------------------------------

    private ReplayReport replayWorkflow(String instanceId, WorkflowEvent.WorkflowStarted started, GraphSpec spec,
                                        List<WorkflowEvent> events, ReplayOptions options) {
        Builder b = new Builder("RUN", "workflow:" + instanceId, options);
        Map<String, WorkflowEvent.StepStarted> lastStart = new HashMap<>();
        Map<String, WorkflowEvent.StepFinished> finished = new HashMap<>();
        Map<String, WorkflowEvent.DecisionTaken> decisions = new HashMap<>();
        List<String> agentSteps = new ArrayList<>();
        for (WorkflowEvent e : events) {
            if (e instanceof WorkflowEvent.StepStarted s) {
                lastStart.put(s.stepKey(), s);
                if ("agent".equals(s.nodeType()) && !agentSteps.contains(s.stepKey())) agentSteps.add(s.stepKey());
            } else if (e instanceof WorkflowEvent.StepFinished f) {
                finished.put(f.stepKey(), f);
            } else if (e instanceof WorkflowEvent.DecisionTaken d) {
                decisions.put(d.nodeId() + "@" + d.stepKey(), d);
            }
        }
        JsonNode input = load(started.inputRef());
        for (String stepKey : agentSteps) {
            WorkflowEvent.StepStarted s = lastStart.get(stepKey);
            WorkflowEvent.StepFinished f = finished.get(stepKey);
            NodeSpec node = spec.node(s.nodeId()).orElse(null);
            if (node == null || f == null) {
                b.notes.add("Step " + stepKey + " did not finish; replay stops there");
                break;
            }
            String sessionId = "step".equals(node.session()) ? instanceId + "/" + stepKey : instanceId;
            String turnId = instanceId + "/" + stepKey + "/a" + s.attempt();
            List<SessionEvent> sessionEvents = sessionEvents(node.agent(), sessionId).toCompletableFuture().join();
            TurnStarted ts = filter(sessionEvents, TurnStarted.class).stream()
                    .filter(t -> t.turnId().equals(turnId)).findFirst().orElse(null);
            if (ts == null) {
                b.notes.add("No recorded turn " + turnId + " for step " + stepKey);
                break;
            }
            JsonNode newOutput = runTurn(sessionEvents, ts, options, b, node.id() + ": ", node.agent());
            if (b.diverged || newOutput == null) break;

            // Would the decision after this step choose a different path?
            NodeSpec nextNode = f.next() == null ? null : spec.node(f.next()).orElse(null);
            if (nextNode != null && "decision".equals(nextNode.type())) {
                WorkflowEvent.DecisionTaken recorded = null;
                for (WorkflowEvent.DecisionTaken d : decisions.values()) {
                    if (d.nodeId().equals(nextNode.id()) && (recorded == null || isAfter(events, d, f))) recorded = d;
                }
                JsonNode stateAfter = load(f.stateRef());
                if (recorded != null && stateAfter != null) {
                    JsonNode replayedState = Json.withValueAt(stateAfter, node.outputPath(), newOutput);
                    String newNext = evaluateDecision(nextNode, replayedState, input, instanceId, started);
                    boolean same = java.util.Objects.equals(newNext, recorded.next());
                    b.step(new ReplayReport.Step(nextNode.id(), "decision", turnId, Json.text(recorded.next()),
                            Json.text(newNext), same, same ? null : "The workflow would go to " + newNext
                            + " instead of " + recorded.next(), 0, 0, BigDecimal.ZERO, BigDecimal.ZERO));
                    if (!same) {
                        b.diverge("At decision " + nextNode.id() + ": the new output leads to " + newNext
                                + "; the recording went to " + recorded.next());
                        break;
                    }
                }
            }
        }
        return b.build();
    }

    private static boolean isAfter(List<WorkflowEvent> events, WorkflowEvent a, WorkflowEvent b) {
        return events.indexOf(a) > events.indexOf(b);
    }

    private String evaluateDecision(NodeSpec node, JsonNode state, JsonNode input, String instanceId,
                                    WorkflowEvent.WorkflowStarted started) {
        ObjectNode ctx = Json.object();
        ctx.set("state", state);
        ctx.set("input", input == null ? Json.object() : input);
        ctx.set("instance", Json.object().put("id", instanceId).put("workflowId", started.workflowId())
                .put("version", started.version()).put("subjectId", started.subjectId()));
        for (NodeSpec.Branch br : node.branches()) {
            if (svc.expressions.evaluateBoolean(br.when(), ctx)) return br.next();
        }
        return node.otherwise();
    }

    private void stepReplay(List<SessionEvent> events, ReplayOptions options, Builder b) {
        Map<String, ModelCallFinished> finishedById = new HashMap<>();
        Map<String, TurnStarted> turns = new HashMap<>();
        for (SessionEvent e : events) {
            if (e instanceof ModelCallFinished f) finishedById.put(f.callId(), f);
            if (e instanceof TurnStarted t) turns.put(t.turnId(), t);
        }
        for (ModelCallStarted s : filter(events, ModelCallStarted.class)) {
            if (options.turnId() != null && !options.turnId().equals(s.turnId())) continue;
            ModelCallFinished f = finishedById.get(s.callId());
            if (f == null) {
                b.notes.add("Call " + s.callId() + " has no recorded answer; skipped");
                continue;
            }
            JsonNode reqNode = load(s.requestRef());
            JsonNode respNode = load(f.responseRef());
            if (reqNode == null || respNode == null) {
                b.notReplayable("The recorded payloads of call " + s.callId() + " were erased");
                return;
            }
            ModelRequest recordedReq = Json.fromJson(reqNode, ModelRequest.class);
            ModelResponse recorded = Json.fromJson(respNode, ModelResponse.class);
            TurnStarted ts = turns.get(s.turnId());
            ModelRequest req = adjust(recordedReq, ts == null ? null : ts.promptId(), s.promptVersion(), options, b);
            ModelResponse fresh;
            try {
                fresh = gateway(options).call(req).toCompletableFuture().join();
            } catch (RuntimeException e) {
                b.step(new ReplayReport.Step(s.callId(), "model_call", s.turnId(), summary(recorded), null, false,
                        "The new call failed: " + e.getMessage(), recorded.usage().total(), 0,
                        f.cost(), BigDecimal.ZERO));
                continue;
            }
            boolean same = sameDecision(recorded, fresh);
            BigDecimal newCost = svc.prices.cost(req.model(), fresh.usage());
            b.step(new ReplayReport.Step(s.callId(), "model_call", s.turnId(), summary(recorded), summary(fresh), same,
                    same ? null : describeDifference(recorded, fresh), recorded.usage().total(), fresh.usage().total(),
                    f.cost(), newCost));
        }
    }

    /** Re-runs one turn. Returns the new final output, or null if the run stopped before one. */
    private JsonNode runTurn(List<SessionEvent> events, TurnStarted ts, ReplayOptions options, Builder b, String prefix,
                            String agentType) {
        List<ModelCallStarted> calls = new ArrayList<>();
        List<ModelCallFinished> finishes = new ArrayList<>();
        Map<String, String> resultRefByToolCall = new HashMap<>();
        Map<String, String> rawResultByToolCall = new HashMap<>();
        TurnCompleted completed = null;
        for (SessionEvent e : events) {
            if (!ts.turnId().equals(e.turnId())) continue;
            switch (e) {
                case HookApplied h when "AFTER_TOOL_CALL".equals(h.point()) && h.beforeRef() != null
                        && h.toolCallId() != null -> rawResultByToolCall.putIfAbsent(h.toolCallId(), h.beforeRef());
                case ModelCallStarted s -> calls.add(s);
                case ModelCallFinished f -> finishes.add(f);
                case ToolCallFinished t -> resultRefByToolCall.put(t.toolCallId(), t.resultRef());
                case ApprovalDecided a -> { if (a.resultRef() != null) resultRefByToolCall.put(a.toolCallId(), a.resultRef()); }
                case ToolOutcomeResolved r -> { if (r.resultRef() != null) resultRefByToolCall.put(r.toolCallId(), r.resultRef()); }
                case TurnHandedOff h -> resultRefByToolCall.put(h.toolCallId(), h.resultRef());
                case TurnCompleted c -> completed = c;
                default -> { }
            }
        }
        if (calls.isEmpty()) {
            b.notes.add(prefix + "Turn " + ts.turnId() + " made no model calls");
            return null;
        }
        JsonNode firstReq = load(calls.get(0).requestRef());
        if (firstReq == null) {
            b.notReplayable(prefix + "The recorded payloads of turn " + ts.turnId() + " were erased");
            return null;
        }
        record RecordedTool(String tool, JsonNode args, JsonNode result, JsonNode rawResult) {}
        List<RecordedTool> recordedTools = new ArrayList<>();
        long recordedTokens = 0;
        BigDecimal recordedCost = BigDecimal.ZERO;
        for (ModelCallFinished f : finishes) {
            recordedTokens += f.inputTokens() + f.outputTokens();
            recordedCost = recordedCost.add(f.cost());
            for (ToolCallRef r : f.toolCalls()) {
                String resultRef = resultRefByToolCall.get(r.toolCallId());
                String rawRef = rawResultByToolCall.get(r.toolCallId());
                recordedTools.add(new RecordedTool(r.tool(), load(r.argsRef()), resultRef == null ? null : load(resultRef),
                        rawRef == null ? null : load(rawRef)));
            }
        }
        JsonNode recordedOutput = completed == null ? null : load(completed.outputRef());
        ModelRequest base = adjust(Json.fromJson(firstReq, ModelRequest.class), ts.promptId(), calls.get(0).promptVersion(),
                options, b);
        List<ChatMessage> messages = new ArrayList<>(base.messages());
        AgentDefinition def = ts.agentVersion() == null ? null : svc.agents.get(agentType, ts.agentVersion()).orElse(null);
        boolean structured = base.outputSchema() != null || (def != null && def.outputSchema() != null);
        int idx = 0;
        long newTokens = 0;
        BigDecimal newCost = BigDecimal.ZERO;
        for (int call = 0; call < MAX_RUN_CALLS; call++) {
            ModelRequest req = base.withMessages(messages);
            ModelResponse fresh;
            try {
                fresh = gateway(options).call(req).toCompletableFuture().join();
            } catch (RuntimeException e) {
                b.diverge(prefix + "The new run's model call failed: " + e.getMessage());
                return null;
            }
            newTokens += fresh.usage().total();
            newCost = newCost.add(svc.prices.cost(req.model(), fresh.usage()));
            if (fresh.hasToolCalls()) {
                messages.add(ChatMessage.assistant(fresh.text(), fresh.toolCalls()));
                for (ToolCallRequest tc : fresh.toolCalls()) {
                    JsonNode replayed = toolJson(tc.name(), tc.arguments());
                    if (idx >= recordedTools.size()) {
                        b.step(new ReplayReport.Step(prefix + "tool#" + (idx + 1), "tool_call", ts.turnId(), null, replayed,
                                false, "The recording made no further tool call", 0, 0, BigDecimal.ZERO, BigDecimal.ZERO));
                        b.diverge(prefix + "The new run called " + tc.name() + " where the recording gave its answer");
                        return null;
                    }
                    RecordedTool rec = recordedTools.get(idx);
                    boolean same = rec.tool().equals(tc.name()) && Json.sameContent(rec.args(), tc.arguments());
                    b.step(new ReplayReport.Step(prefix + "tool#" + (idx + 1), "tool_call", ts.turnId(),
                            toolJson(rec.tool(), rec.args()), replayed, same, null, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO));
                    if (!same) {
                        b.diverge(prefix + "Tool call " + (idx + 1) + ": the new run called " + tc.name() + " "
                                + Json.write(tc.arguments()) + "; the recording called " + rec.tool() + " "
                                + Json.write(rec.args()));
                        return null;
                    }
                    if (rec.result() == null) {
                        b.notes.add(prefix + "Tool call " + (idx + 1) + " has no recorded result; replay stops there");
                        return null;
                    }
                    JsonNode result = rec.result();
                    if (options.runHooks() && def != null) {
                        result = rerunToolHooks(def, ts, tc, rec.rawResult() != null ? rec.rawResult() : rec.result(),
                                rec.result(), b, prefix + "Tool call " + (idx + 1) + ": ");
                    }
                    messages.add(ChatMessage.toolResult(tc.id(), tc.name(),
                            result.isTextual() ? result.asText() : Json.write(result)));
                    idx++;
                }
                continue;
            }
            if (idx < recordedTools.size()) {
                RecordedTool next = recordedTools.get(idx);
                b.step(new ReplayReport.Step(prefix + "tool#" + (idx + 1), "tool_call", ts.turnId(),
                        toolJson(next.tool(), next.args()), null, false, "The new run answered without this call",
                        0, 0, BigDecimal.ZERO, BigDecimal.ZERO));
                b.diverge(prefix + "The new run answered before calling " + next.tool() + ", which the recording called");
                return null;
            }
            JsonNode newOutput = structured ? Json.parseLenient(fresh.text()) : null;
            if (newOutput == null) newOutput = Json.object().put("text", fresh.text() == null ? "" : fresh.text());
            boolean same = recordedOutput != null && (Json.sameContent(recordedOutput, newOutput)
                    || normalize(recordedOutput.path("text").asText(null)).equals(normalize(newOutput.path("text").asText(null)))
                    && recordedOutput.has("text"));
            b.step(new ReplayReport.Step(prefix + "output", "final_output", ts.turnId(), recordedOutput, newOutput, same,
                    recordedOutput == null ? "The recorded turn did not complete" : null, recordedTokens, newTokens,
                    recordedCost, newCost));
            return newOutput;
        }
        b.diverge(prefix + "The new run made " + MAX_RUN_CALLS + " model calls without answering");
        return null;
    }

    /**
     * Runs the agent's current tool hooks on a replayed call: a denial becomes the result the model sees, and the
     * after-call hooks see the tool's raw recorded result. Differences from the recorded result are noted.
     */
    private JsonNode rerunToolHooks(AgentDefinition def, TurnStarted ts, ToolCallRequest tc, JsonNode raw,
                                    JsonNode recorded, Builder b, String prefix) {
        com.provenmap.durableagents.hook.HookContext hc = new com.provenmap.durableagents.hook.HookContext(def.type(), "replay", ts.turnId(),
                def.version(), ts.subjectId(), svc.skillSettings(def), svc.expressions);
        JsonNode result = raw;
        for (com.provenmap.durableagents.hook.AgentHook h : def.hooks()) {
            if (!h.points().contains(com.provenmap.durableagents.hook.HookPoint.BEFORE_TOOL_CALL)) continue;
            com.provenmap.durableagents.hook.HookDecision d = h.beforeToolCall(hc, tc.name(), tc.arguments()).toCompletableFuture().join();
            if (d != null && (d.kind() == com.provenmap.durableagents.hook.HookDecision.Kind.DENY)) {
                result = Json.object().put("error", d.text() == null ? "Not allowed" : d.text()).put("deniedBy", "hook");
                b.notes.add(prefix + "hook " + h.id() + " denies the call");
                break;
            }
            if (d != null && d.kind() == com.provenmap.durableagents.hook.HookDecision.Kind.ASK) {
                b.notes.add(prefix + "hook " + h.id() + " would ask " + d.role() + " to approve");
            }
        }
        if (!result.has("deniedBy")) {
            List<com.provenmap.durableagents.hook.AgentHook> after = new ArrayList<>();
            for (com.provenmap.durableagents.hook.AgentHook h : def.hooks()) {
                if (h.points().contains(com.provenmap.durableagents.hook.HookPoint.AFTER_TOOL_CALL)) after.add(h);
            }
            java.util.Collections.reverse(after);
            for (com.provenmap.durableagents.hook.AgentHook h : after) {
                com.provenmap.durableagents.hook.HookDecision d = h.afterToolCall(hc, tc.name(), tc.arguments(), result)
                        .toCompletableFuture().join();
                if (d != null && d.kind() == com.provenmap.durableagents.hook.HookDecision.Kind.REPLACE && d.value() != null) {
                    result = d.value();
                }
            }
        }
        if (!Json.sameContent(result, recorded)) {
            b.notes.add(prefix + "with the hooks run again the model sees " + Json.write(result) + " where it saw "
                    + Json.write(recorded));
        }
        return result;
    }

    private ModelRequest adjust(ModelRequest req, String promptId, String recordedVersion, ReplayOptions o, Builder b) {
        ModelRequest out = o.model() != null ? req.withModel(o.model()) : req;
        if (o.promptVersion() != null && promptId != null && !o.promptVersion().equals(recordedVersion)) {
            PromptTemplate oldP = svc.agents.prompt(promptId, recordedVersion).orElse(null);
            PromptTemplate newP = svc.agents.prompt(promptId, o.promptVersion()).orElse(null);
            if (newP == null) {
                b.noteOnce("Prompt " + promptId + " has no version " + o.promptVersion() + "; the recorded prompt was used");
                return out;
            }
            List<ChatMessage> msgs = new ArrayList<>(out.messages());
            if (!msgs.isEmpty() && msgs.get(0).role() == Role.SYSTEM && oldP != null
                    && msgs.get(0).content().startsWith(oldP.text())) {
                msgs.set(0, ChatMessage.system(newP.text() + msgs.get(0).content().substring(oldP.text().length())));
                out = out.withMessages(msgs);
            } else {
                b.noteOnce("The recorded system message does not start with prompt " + promptId + " version "
                        + recordedVersion + "; the recorded prompt was used");
            }
        }
        return out;
    }

    private ModelGateway gateway(ReplayOptions o) {
        return o.gateway() != null ? o.gateway() : svc.models;
    }

    private CompletionStage<List<SessionEvent>> sessionEvents(String agentType, String sessionId) {
        return reader().events(PersistenceIds.session(agentType, sessionId)).thenApply(raw -> {
            List<SessionEvent> out = new ArrayList<>();
            for (Object o : raw) if (o instanceof SessionEvent e) out.add(e);
            return out;
        });
    }

    private JsonNode load(String ref) {
        if (ref == null) return null;
        return svc.payloads.get(ref).toCompletableFuture().join().orElse(null);
    }

    private static boolean sameDecision(ModelResponse a, ModelResponse b) {
        if (a.hasToolCalls() || b.hasToolCalls()) {
            if (a.toolCalls().size() != b.toolCalls().size()) return false;
            List<String> x = new ArrayList<>();
            List<String> y = new ArrayList<>();
            for (ToolCallRequest t : a.toolCalls()) x.add(t.name() + Json.canonical(nn(t.arguments())));
            for (ToolCallRequest t : b.toolCalls()) y.add(t.name() + Json.canonical(nn(t.arguments())));
            java.util.Collections.sort(x);
            java.util.Collections.sort(y);
            return x.equals(y);
        }
        JsonNode ja = Json.parseLenient(a.text());
        JsonNode jb = Json.parseLenient(b.text());
        if (ja != null && jb != null) return Json.sameContent(ja, jb);
        return normalize(a.text()).equals(normalize(b.text()));
    }

    private static String describeDifference(ModelResponse recorded, ModelResponse fresh) {
        if (recorded.hasToolCalls() || fresh.hasToolCalls()) {
            return "Recorded tool calls " + names(recorded) + "; new tool calls " + names(fresh);
        }
        return "The answer text differs";
    }

    private static String names(ModelResponse r) {
        return r.toolCalls().stream().map(ToolCallRequest::name).toList().toString();
    }

    private static JsonNode nn(JsonNode n) {
        return n == null ? Json.object() : n;
    }

    private static String normalize(String s) {
        return s == null ? "" : s.strip().replaceAll("\\s+", " ").toLowerCase();
    }

    private static JsonNode summary(ModelResponse r) {
        ObjectNode o = Json.object();
        o.put("text", r.text());
        ArrayNode calls = o.putArray("toolCalls");
        for (ToolCallRequest t : r.toolCalls()) calls.add(toolJson(t.name(), t.arguments()));
        return o;
    }

    private static ObjectNode toolJson(String name, JsonNode args) {
        ObjectNode o = Json.object().put("tool", name);
        o.set("arguments", args == null ? Json.object() : args);
        return o;
    }

    private static <T> List<T> filter(Collection<?> events, Class<T> type) {
        List<T> out = new ArrayList<>();
        for (Object e : events) if (type.isInstance(e)) out.add(type.cast(e));
        return out;
    }

    private static <T> T first(Collection<?> events, Class<T> type) {
        for (Object e : events) if (type.isInstance(e)) return type.cast(e);
        return null;
    }

    private JournalReader reader() {
        if (reader == null) {
            synchronized (this) {
                if (reader == null) reader = new JournalReader(svc.system);
            }
        }
        return reader;
    }

    private synchronized ReplayReport keep(ReplayReport r) {
        reports.addFirst(r);
        while (reports.size() > REPORTS_KEPT) reports.removeLast();
        svc.activity.publish("replay", r.id(), "ReplayReport", Json.object().put("target", r.target())
                .put("mode", r.mode()).put("matched", r.matched()).put("compared", r.compared())
                .put("diverged", r.diverged()));
        return r;
    }

    /** Persistence ids of the library's entities. */
    public static final class PersistenceIds {
        private PersistenceIds() {}

        public static String session(String agentType, String sessionId) {
            return AgentSessionEntity.TYPE_KEY.name() + "|" + AgentSessionEntity.entityId(agentType, sessionId);
        }

        public static String workflow(String instanceId) {
            return WorkflowEntity.TYPE_KEY.name() + "|" + instanceId;
        }
    }

    private final class Builder {
        final String id = UUID.randomUUID().toString();
        final String mode;
        final String target;
        final ReplayOptions options;
        final Instant startedAt = Instant.now();
        final List<ReplayReport.Step> steps = new ArrayList<>();
        final Set<String> notes = new LinkedHashSet<>();
        boolean diverged = false;
        boolean notReplayable = false;
        String divergence;

        Builder(String mode, String target, ReplayOptions options) {
            this.mode = mode;
            this.target = target;
            this.options = options;
        }

        void step(ReplayReport.Step s) {
            steps.add(s);
        }

        void diverge(String where) {
            if (!diverged) {
                diverged = true;
                divergence = where;
            }
        }

        void notReplayable(String why) {
            notReplayable = true;
            notes.add("Not replayable: " + why);
        }

        void noteOnce(String n) {
            notes.add(n);
        }

        ReplayReport build() {
            int matched = 0;
            long recTokens = 0, newTokens = 0;
            BigDecimal recCost = BigDecimal.ZERO, newCost = BigDecimal.ZERO;
            for (ReplayReport.Step s : steps) {
                if (s.match()) matched++;
                recTokens += s.recordedTokens();
                newTokens += s.replayedTokens();
                recCost = recCost.add(s.recordedCost() == null ? BigDecimal.ZERO : s.recordedCost());
                newCost = newCost.add(s.replayedCost() == null ? BigDecimal.ZERO : s.replayedCost());
            }
            return new ReplayReport(id, mode, target, options.model(), options.promptVersion(), startedAt, Instant.now(),
                    List.copyOf(steps), matched, steps.size(), diverged, divergence, recTokens, newTokens, recCost,
                    newCost, List.copyOf(notes));
        }
    }
}
