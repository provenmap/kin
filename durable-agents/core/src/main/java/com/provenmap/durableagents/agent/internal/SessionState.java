package com.provenmap.durableagents.agent.internal;

import com.provenmap.durableagents.agent.CallContext;
import com.provenmap.durableagents.agent.Overrides;
import com.provenmap.durableagents.agent.ReplyTarget;
import com.provenmap.durableagents.approval.ApprovalMode;
import com.provenmap.durableagents.approval.Decision;
import com.provenmap.durableagents.internal.JsonSerializable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The state of one agent session, rebuilt from its events. It holds payload ids, never payload text.
 * The entity keeps the text it needs in memory and reloads it from the payload store after recovery.
 *
 * @param delegatedCost  what the agents this session called have spent, over all its turns
 * @param openCalls      calls started with mode START whose answer has not arrived
 * @param pendingResults answers of such calls that arrived while a turn was running; they join the history
 *                       when the turn ends
 * @param wakeRequested  a pending answer asked to start a turn of this session once the running turn ends
 */
public record SessionState(String agentType, String sessionId, List<HistoryItem> history, ActiveTurn turn,
                           List<TurnRecord> recentTurns, long inputTokens, long outputTokens, BigDecimal cost,
                           boolean paused, String pauseReason, int seq, BigDecimal delegatedCost,
                           List<OpenCall> openCalls, List<HistoryItem> pendingResults, boolean wakeRequested)
        implements JsonSerializable {

    static final int RECENT_TURNS_KEPT = 50;

    public SessionState {
        delegatedCost = delegatedCost == null ? BigDecimal.ZERO : delegatedCost;
        openCalls = openCalls == null ? List.of() : List.copyOf(openCalls);
        pendingResults = pendingResults == null ? List.of() : List.copyOf(pendingResults);
    }

    public enum ItemKind { USER, ASSISTANT, TOOL, SUMMARY, FEEDBACK, AGENT_RESULT }

    /** One message of the conversation, by payload id. */
    public record HistoryItem(ItemKind kind, String ref, String toolCallId, String toolName, String turnId)
            implements JsonSerializable {}

    public enum Phase {
        /** The next step is a model call. */
        READY,
        /** A model call has started and has not finished. */
        MODEL_IN_FLIGHT,
        /** The model answered without tool calls; the answer is checked next. */
        FINAL,
        /** The model asked for tool calls; they run at the same time unless the agent asks for one at a time. */
        TOOLS
    }

    public enum ToolStatus { PENDING, AWAITING_APPROVAL, APPROVED, RUNNING, WAITING_RETRY, OUTCOME_UNKNOWN, DONE }

    /** A running call of another agent, held by the tool item that made it. */
    public record AgentCallRef(String agentType, String sessionId, String childTurnId, String mode, Instant timeoutAt,
                               String inputRef, CallContext callContext) implements JsonSerializable {}

    /** A call started with mode START that has not answered yet. */
    public record OpenCall(String callId, String turnId, String tool, String agentType, String sessionId,
                           String childTurnId, String inputRef, CallContext callContext, String subjectId)
            implements JsonSerializable {}

    public record ToolItem(String toolCallId, String tool, String argsRef, ToolStatus status, String execArgsRef,
                           String taskId, ApprovalMode mode, String role, String escalateTo, Long timeoutMillis,
                           Instant deadline, boolean escalated, String callId, boolean idempotent, int attempt,
                           Instant retryAt, AgentCallRef call) implements JsonSerializable {

        ToolItem withStatus(ToolStatus s) {
            return new ToolItem(toolCallId, tool, argsRef, s, execArgsRef, taskId, mode, role, escalateTo,
                    timeoutMillis, deadline, escalated, callId, idempotent, attempt, retryAt, call);
        }

        ToolItem running(String newCallId, String newExecArgsRef, boolean newIdempotent, int newAttempt,
                         AgentCallRef newCall) {
            return new ToolItem(toolCallId, tool, argsRef, ToolStatus.RUNNING, newExecArgsRef, taskId, mode, role,
                    escalateTo, timeoutMillis, deadline, escalated, newCallId, newIdempotent, newAttempt, null, newCall);
        }

        public boolean isAgentCall() {
            return call != null;
        }
    }

    public record ActiveTurn(String turnId, String agentVersion, String promptId, String promptVersion, String model,
                             boolean usingFallback, String subjectId, ReplyTarget replyTo, Overrides overrides,
                             int modelCalls, int modelAttempt, int outputRetries, long inputTokens,
                             long outputTokens, BigDecimal cost, Phase phase, String inFlightCallId,
                             String inFlightRequestRef, String lastResponseRef, List<ToolItem> tools,
                             Instant retryAt, Instant startedAt, CallContext callContext,
                             long delegatedTokens, BigDecimal delegatedCost) implements JsonSerializable {

        public ActiveTurn {
            tools = tools == null ? List.of() : tools;
            delegatedCost = delegatedCost == null ? BigDecimal.ZERO : delegatedCost;
        }

        public ToolItem tool(String toolCallId) {
            for (ToolItem t : tools) if (t.toolCallId().equals(toolCallId)) return t;
            return null;
        }

        /** Tokens used by this turn and the agents it called. */
        public long totalTokens() {
            return inputTokens + outputTokens + delegatedTokens;
        }

        public BigDecimal totalCost() {
            return cost.add(delegatedCost);
        }

        ActiveTurn with(Phase p) {
            return new ActiveTurn(turnId, agentVersion, promptId, promptVersion, model, usingFallback, subjectId,
                    replyTo, overrides, modelCalls, modelAttempt, outputRetries, inputTokens, outputTokens, cost, p,
                    inFlightCallId, inFlightRequestRef, lastResponseRef, tools, retryAt, startedAt, callContext,
                    delegatedTokens, delegatedCost);
        }

        ActiveTurn withTools(List<ToolItem> newTools, Phase p) {
            return new ActiveTurn(turnId, agentVersion, promptId, promptVersion, model, usingFallback, subjectId,
                    replyTo, overrides, modelCalls, modelAttempt, outputRetries, inputTokens, outputTokens, cost, p,
                    inFlightCallId, inFlightRequestRef, lastResponseRef, newTools, retryAt, startedAt, callContext,
                    delegatedTokens, delegatedCost);
        }

        ActiveTurn plusDelegated(long tokens, BigDecimal c) {
            return new ActiveTurn(turnId, agentVersion, promptId, promptVersion, model, usingFallback, subjectId,
                    replyTo, overrides, modelCalls, modelAttempt, outputRetries, inputTokens, outputTokens, cost, phase,
                    inFlightCallId, inFlightRequestRef, lastResponseRef, tools, retryAt, startedAt, callContext,
                    delegatedTokens + tokens, delegatedCost.add(c));
        }

        ActiveTurn replaceTool(ToolItem item) {
            List<ToolItem> list = new ArrayList<>(tools);
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).toolCallId().equals(item.toolCallId())) list.set(i, item);
            }
            boolean allDone = list.stream().allMatch(t -> t.status() == ToolStatus.DONE);
            return allDone ? withTools(List.of(), Phase.READY) : withTools(list, Phase.TOOLS);
        }
    }

    /**
     * A finished turn, kept so a repeated request for the same turn id is answered from the record.
     *
     * @param handedOffTo for a turn that handed its conversation over: the other agent's type, session and turn,
     *                    separated by tabs
     */
    public record TurnRecord(String turnId, boolean completed, String outputRef, String failureKind, String message,
                             long inputTokens, long outputTokens, BigDecimal cost, String agentVersion, String model,
                             ReplyTarget replyTo, Instant at, String handedOffTo, BigDecimal delegatedCost)
            implements JsonSerializable {

        public TurnRecord {
            delegatedCost = delegatedCost == null ? BigDecimal.ZERO : delegatedCost;
        }

        public boolean cancelled() {
            return "CANCELLED".equals(failureKind);
        }
    }

    public static SessionState empty(String agentType, String sessionId) {
        return new SessionState(agentType, sessionId, List.of(), null, List.of(), 0, 0, BigDecimal.ZERO, false, null, 0,
                BigDecimal.ZERO, List.of(), List.of(), false);
    }

    public TurnRecord recentTurn(String turnId) {
        for (TurnRecord r : recentTurns) if (r.turnId().equals(turnId)) return r;
        return null;
    }

    public OpenCall openCall(String callId) {
        for (OpenCall c : openCalls) if (c.callId().equals(callId)) return c;
        return null;
    }

    /** Every payload id the entity may need in memory: history, the active turn's request, arguments and answer. */
    public Set<String> referencedPayloads() {
        Set<String> ids = new LinkedHashSet<>();
        for (HistoryItem h : history) ids.add(h.ref());
        for (HistoryItem h : pendingResults) ids.add(h.ref());
        for (OpenCall c : openCalls) if (c.inputRef() != null) ids.add(c.inputRef());
        if (turn != null) {
            if (turn.inFlightRequestRef() != null) ids.add(turn.inFlightRequestRef());
            if (turn.lastResponseRef() != null) ids.add(turn.lastResponseRef());
            for (ToolItem t : turn.tools()) {
                if (t.argsRef() != null) ids.add(t.argsRef());
                if (t.execArgsRef() != null) ids.add(t.execArgsRef());
                if (t.call() != null && t.call().inputRef() != null) ids.add(t.call().inputRef());
            }
        }
        return ids;
    }

    // ---- small copies ----

    private SessionState with(List<HistoryItem> h, ActiveTurn t) {
        return new SessionState(agentType, sessionId, h, t, recentTurns, inputTokens, outputTokens, cost, paused,
                pauseReason, seq, delegatedCost, openCalls, pendingResults, wakeRequested);
    }

    private SessionState withTotals(List<HistoryItem> h, ActiveTurn t, long in, long out, BigDecimal c, int newSeq) {
        return new SessionState(agentType, sessionId, h, t, recentTurns, in, out, c, paused, pauseReason, newSeq,
                delegatedCost, openCalls, pendingResults, wakeRequested);
    }

    private SessionState withPause(boolean p, String reason) {
        return new SessionState(agentType, sessionId, history, turn, recentTurns, inputTokens, outputTokens, cost, p,
                reason, seq, delegatedCost, openCalls, pendingResults, wakeRequested);
    }

    private SessionState withCalls(List<HistoryItem> h, List<OpenCall> calls, List<HistoryItem> pending, boolean wake,
                                   BigDecimal delegated, ActiveTurn t) {
        return new SessionState(agentType, sessionId, h, t, recentTurns, inputTokens, outputTokens, cost, paused,
                pauseReason, seq, delegated, calls, pending, wake);
    }

    private static List<HistoryItem> plus(List<HistoryItem> h, HistoryItem item) {
        List<HistoryItem> out = new ArrayList<>(h);
        out.add(item);
        return out;
    }

    private static ActiveTurn copy(ActiveTurn t, String model, boolean usingFallback, int modelCalls, int modelAttempt,
                                   int outputRetries, long in, long out, BigDecimal c, Phase phase,
                                   String inFlightCallId, String inFlightRequestRef, String lastResponseRef,
                                   List<ToolItem> tools, Instant retryAt) {
        return new ActiveTurn(t.turnId(), t.agentVersion(), t.promptId(), t.promptVersion(), model, usingFallback,
                t.subjectId(), t.replyTo(), t.overrides(), modelCalls, modelAttempt, outputRetries, in, out, c, phase,
                inFlightCallId, inFlightRequestRef, lastResponseRef, tools, retryAt, t.startedAt(), t.callContext(),
                t.delegatedTokens(), t.delegatedCost());
    }

    public SessionState apply(SessionEvent event) {
        return switch (event) {
            case SessionEvent.TurnStarted e -> {
                ActiveTurn t = new ActiveTurn(e.turnId(), e.agentVersion(), e.promptId(), e.promptVersion(), e.model(),
                        false, e.subjectId(), e.replyTo(), e.overrides(), 0, 0, 0, 0, 0, BigDecimal.ZERO, Phase.READY,
                        null, null, null, List.of(), null, e.at(), e.callContext(), 0, BigDecimal.ZERO);
                SessionState s = new SessionState(agentType, sessionId, history, turn, recentTurns, inputTokens,
                        outputTokens, cost, paused, pauseReason, seq, delegatedCost, openCalls, pendingResults, false);
                yield s.with(plus(history, new HistoryItem(ItemKind.USER, e.inputRef(), null, null, e.turnId())), t);
            }
            case SessionEvent.ModelCallStarted e -> {
                ActiveTurn t = turn;
                ActiveTurn nt = copy(t, t.model(), t.usingFallback(), t.modelCalls() + 1, t.modelAttempt(),
                        t.outputRetries(), t.inputTokens(), t.outputTokens(), t.cost(), Phase.MODEL_IN_FLIGHT,
                        e.callId(), e.requestRef(), t.lastResponseRef(), t.tools(), null);
                yield withTotals(history, nt, inputTokens, outputTokens, cost, seq + 1);
            }
            case SessionEvent.ModelCallFinished e -> {
                ActiveTurn t = turn;
                List<ToolItem> items = new ArrayList<>();
                for (SessionEvent.ToolCallRef r : e.toolCalls()) {
                    items.add(new ToolItem(r.toolCallId(), r.tool(), r.argsRef(), ToolStatus.PENDING, null, null, null,
                            null, null, null, null, false, null, false, 0, null, null));
                }
                Phase p = items.isEmpty() ? Phase.FINAL : Phase.TOOLS;
                ActiveTurn nt = copy(t, t.model(), t.usingFallback(), t.modelCalls(), 0, t.outputRetries(),
                        t.inputTokens() + e.inputTokens(), t.outputTokens() + e.outputTokens(), t.cost().add(e.cost()),
                        p, null, null, e.responseRef(), items, null);
                yield withTotals(plus(history, new HistoryItem(ItemKind.ASSISTANT, e.responseRef(), null, null,
                                e.turnId())), nt, inputTokens + e.inputTokens(), outputTokens + e.outputTokens(),
                        cost.add(e.cost()), seq);
            }
            case SessionEvent.ModelCallFailed e -> {
                ActiveTurn t = turn;
                boolean fb = e.switchToFallback();
                ActiveTurn nt = copy(t, fb ? e.fallbackModel() : t.model(), t.usingFallback() || fb, t.modelCalls(),
                        fb ? 0 : t.modelAttempt() + 1, t.outputRetries(), t.inputTokens(), t.outputTokens(), t.cost(),
                        Phase.READY, null, null, t.lastResponseRef(), t.tools(), e.retryAt());
                yield with(history, nt);
            }
            case SessionEvent.HistorySummarised e -> {
                List<HistoryItem> kept = new ArrayList<>();
                kept.add(new HistoryItem(ItemKind.SUMMARY, e.summaryRef(), null, null, e.turnId()));
                kept.addAll(history.subList(Math.min(e.replacedItems(), history.size()), history.size()));
                ActiveTurn t = turn;
                ActiveTurn nt = t == null ? null : copy(t, t.model(), t.usingFallback(), t.modelCalls(),
                        t.modelAttempt(), t.outputRetries(), t.inputTokens() + e.inputTokens(),
                        t.outputTokens() + e.outputTokens(), t.cost().add(e.cost()), t.phase(), t.inFlightCallId(),
                        t.inFlightRequestRef(), t.lastResponseRef(), t.tools(), t.retryAt());
                yield withTotals(kept, nt, inputTokens + e.inputTokens(), outputTokens + e.outputTokens(),
                        cost.add(e.cost()), seq);
            }
            case SessionEvent.OutputRejected e -> {
                ActiveTurn t = turn;
                ActiveTurn nt = copy(t, t.model(), t.usingFallback(), t.modelCalls(), 0, t.outputRetries() + 1,
                        t.inputTokens(), t.outputTokens(), t.cost(), Phase.READY, null, null, t.lastResponseRef(),
                        List.of(), null);
                yield with(plus(history, new HistoryItem(ItemKind.FEEDBACK, e.feedbackRef(), null, null, e.turnId())), nt);
            }
            case SessionEvent.ApprovalRequested e -> {
                ToolItem i = turn.tool(e.toolCallId());
                ToolItem ni = new ToolItem(i.toolCallId(), i.tool(), i.argsRef(), ToolStatus.AWAITING_APPROVAL, e.execArgsRef(),
                        e.taskId(), e.mode(), e.role(), e.escalateTo(), e.timeoutMillis(), e.deadline(), false, null,
                        false, 0, null, null);
                yield with(history, turn.replaceTool(ni));
            }
            case SessionEvent.ApprovalEscalated e -> {
                ToolItem i = turn.tool(e.toolCallId());
                ToolItem ni = new ToolItem(i.toolCallId(), i.tool(), i.argsRef(), i.status(), i.execArgsRef(),
                        i.taskId(), i.mode(), e.role(), i.escalateTo(), i.timeoutMillis(), e.deadline(), true,
                        i.callId(), i.idempotent(), i.attempt(), i.retryAt(), i.call());
                yield with(history, turn.replaceTool(ni));
            }
            case SessionEvent.ApprovalDecided e -> {
                ToolItem i = turn.tool(e.toolCallId());
                boolean runs = e.decision() == Decision.Kind.APPROVE || e.decision() == Decision.Kind.EDIT_AND_APPROVE;
                if (runs) {
                    ToolItem ni = new ToolItem(i.toolCallId(), i.tool(), i.argsRef(), ToolStatus.APPROVED,
                            e.execArgsRef(), i.taskId(), i.mode(), i.role(), i.escalateTo(), i.timeoutMillis(),
                            null, i.escalated(), null, false, 0, null, null);
                    yield with(history, turn.replaceTool(ni));
                }
                yield with(plus(history, new HistoryItem(ItemKind.TOOL, e.resultRef(), i.toolCallId(), i.tool(),
                        e.turnId())), turn.replaceTool(i.withStatus(ToolStatus.DONE)));
            }
            case SessionEvent.ToolCallStarted e -> {
                ToolItem i = turn.tool(e.toolCallId());
                yield with(history, turn.replaceTool(i.running(e.callId(), e.execArgsRef(), e.idempotent(),
                        e.attempt(), null)));
            }
            case SessionEvent.AgentCallStarted e -> {
                ToolItem i = turn.tool(e.toolCallId());
                if ("START".equals(e.mode())) {
                    // The tool returns at once; its result follows as a ToolCallFinished. The answer comes later.
                    List<OpenCall> calls = new ArrayList<>(openCalls);
                    calls.add(new OpenCall(e.callId(), e.turnId(), e.tool(), e.agentType(), e.sessionId(),
                            e.childTurnId(), e.inputRef(), e.callContext(), turn.subjectId()));
                    yield withCalls(history, calls, pendingResults, wakeRequested, delegatedCost, turn);
                }
                AgentCallRef ref = new AgentCallRef(e.agentType(), e.sessionId(), e.childTurnId(), e.mode(),
                        e.timeoutAt(), e.inputRef(), e.callContext());
                yield with(history, turn.replaceTool(i.running(e.callId(), i.execArgsRef() == null ? i.argsRef()
                        : i.execArgsRef(), true, i.attempt(), ref)));
            }
            case SessionEvent.ToolCallFinished e -> {
                ToolItem i = turn.tool(e.toolCallId());
                yield with(plus(history, new HistoryItem(ItemKind.TOOL, e.resultRef(), i.toolCallId(), i.tool(),
                        e.turnId())), turn.replaceTool(i.withStatus(ToolStatus.DONE)));
            }
            case SessionEvent.DelegatedCostAdded e -> {
                ActiveTurn nt = turn == null || e.toolCallId() == null ? turn
                        : turn.plusDelegated(e.inputTokens() + e.outputTokens(), e.cost());
                yield withCalls(history, openCalls, pendingResults, wakeRequested, delegatedCost.add(e.cost()), nt);
            }
            case SessionEvent.ToolCallFailed e -> {
                if (!e.willRetry()) yield this;
                ToolItem i = turn.tool(e.toolCallId());
                ToolItem ni = new ToolItem(i.toolCallId(), i.tool(), i.argsRef(), ToolStatus.WAITING_RETRY,
                        i.execArgsRef(), i.taskId(), i.mode(), i.role(), i.escalateTo(), i.timeoutMillis(),
                        i.deadline(), i.escalated(), i.callId(), i.idempotent(), i.attempt() + 1, e.retryAt(), null);
                yield with(history, turn.replaceTool(ni));
            }
            case SessionEvent.ToolOutcomeUnknown e -> {
                ToolItem i = turn.tool(e.toolCallId());
                ToolItem ni = new ToolItem(i.toolCallId(), i.tool(), i.argsRef(), ToolStatus.OUTCOME_UNKNOWN,
                        i.execArgsRef(), e.taskId(), i.mode(), i.role(), i.escalateTo(), i.timeoutMillis(),
                        i.deadline(), i.escalated(), i.callId(), i.idempotent(), i.attempt(), null, i.call());
                yield with(history, turn.replaceTool(ni));
            }
            case SessionEvent.ToolOutcomeResolved e -> {
                ToolItem i = turn.tool(e.toolCallId());
                yield switch (e.decision()) {
                    case RETRY -> with(history, turn.replaceTool(new ToolItem(i.toolCallId(), i.tool(), i.argsRef(),
                            ToolStatus.APPROVED, i.execArgsRef(), i.taskId(), i.mode(), i.role(), i.escalateTo(),
                            i.timeoutMillis(), i.deadline(), i.escalated(), i.callId(), i.idempotent(),
                            i.attempt() + 1, null, null)));
                    case MARK_DONE -> with(plus(history, new HistoryItem(ItemKind.TOOL, e.resultRef(), i.toolCallId(),
                            i.tool(), e.turnId())), turn.replaceTool(i.withStatus(ToolStatus.DONE)));
                    default -> this;
                };
            }
            case SessionEvent.BudgetExceeded e -> this;
            case SessionEvent.TurnCompleted e -> finish(new TurnRecord(e.turnId(), true, e.outputRef(), null, null,
                    e.inputTokens(), e.outputTokens(), e.cost(), e.agentVersion(), e.model(), turn.replyTo(), e.at(),
                    null, turn.delegatedCost()), history);
            case SessionEvent.TurnFailed e -> finish(new TurnRecord(e.turnId(), false, null, e.failureKind(),
                    e.message(), e.inputTokens(), e.outputTokens(), e.cost(),
                    turn == null ? null : turn.agentVersion(), turn == null ? null : turn.model(),
                    turn == null ? new ReplyTarget.None() : turn.replyTo(), e.at(), null,
                    turn == null ? null : turn.delegatedCost()), history);
            case SessionEvent.TurnCancelled e -> finish(new TurnRecord(e.turnId(), false, null, "CANCELLED",
                    e.reason(), e.inputTokens(), e.outputTokens(), e.cost(),
                    turn == null ? null : turn.agentVersion(), turn == null ? null : turn.model(),
                    turn == null ? new ReplyTarget.None() : turn.replyTo(), e.at(), null,
                    turn == null ? null : turn.delegatedCost()), history);
            case SessionEvent.TurnHandedOff e -> {
                List<HistoryItem> h = plus(history, new HistoryItem(ItemKind.TOOL, e.resultRef(), e.toolCallId(),
                        e.tool(), e.turnId()));
                yield finish(new TurnRecord(e.turnId(), false, null, "HANDED_OFF",
                        "Handed off to " + e.agentType(), e.inputTokens(), e.outputTokens(), e.cost(),
                        turn == null ? null : turn.agentVersion(), turn == null ? null : turn.model(),
                        turn == null ? new ReplyTarget.None() : turn.replyTo(), e.at(),
                        e.agentType() + "\t" + e.sessionId() + "\t" + e.childTurnId(),
                        turn == null ? null : turn.delegatedCost()), h);
            }
            case SessionEvent.AgentResultArrived e -> {
                List<OpenCall> calls = new ArrayList<>(openCalls);
                calls.removeIf(c -> c.callId().equals(e.callId()));
                HistoryItem item = new HistoryItem(ItemKind.AGENT_RESULT, e.resultRef(), e.callId(), e.agentType(),
                        e.turnId());
                if (turn == null) {
                    yield withCalls(plus(history, item), calls, pendingResults, wakeRequested || e.wake(), delegatedCost,
                            null);
                }
                yield withCalls(history, calls, plus(pendingResults, item), wakeRequested || e.wake(), delegatedCost,
                        turn);
            }
            case SessionEvent.HookApplied e -> this;
            case SessionEvent.SessionPaused e -> withPause(true, e.reason());
            case SessionEvent.SessionResumed e -> withPause(false, null);
        };
    }

    private SessionState finish(TurnRecord record, List<HistoryItem> h) {
        List<TurnRecord> recent = new ArrayList<>(recentTurns);
        recent.add(record);
        if (recent.size() > RECENT_TURNS_KEPT) recent = recent.subList(recent.size() - RECENT_TURNS_KEPT, recent.size());
        List<HistoryItem> merged = new ArrayList<>(h);
        merged.addAll(pendingResults);
        return new SessionState(agentType, sessionId, merged, null, List.copyOf(recent), inputTokens, outputTokens,
                cost, paused, pauseReason, seq, delegatedCost, openCalls, List.of(), wakeRequested);
    }
}
