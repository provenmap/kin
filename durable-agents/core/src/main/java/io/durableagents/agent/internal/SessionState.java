package io.durableagents.agent.internal;

import io.durableagents.agent.Overrides;
import io.durableagents.agent.ReplyTarget;
import io.durableagents.approval.ApprovalMode;
import io.durableagents.approval.Decision;
import io.durableagents.internal.JsonSerializable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The state of one agent session, rebuilt from its events. It holds payload ids, never payload text.
 * The entity keeps the text it needs in memory and reloads it from the payload store after recovery.
 */
public record SessionState(String agentType, String sessionId, List<HistoryItem> history, ActiveTurn turn,
                           List<TurnRecord> recentTurns, long inputTokens, long outputTokens, BigDecimal cost,
                           boolean paused, String pauseReason, int seq) implements JsonSerializable {

    static final int RECENT_TURNS_KEPT = 50;

    public enum ItemKind { USER, ASSISTANT, TOOL, SUMMARY, FEEDBACK }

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
        /** The model asked for tool calls; they are handled one at a time, in order. */
        TOOLS
    }

    public enum ToolStatus { PENDING, AWAITING_APPROVAL, APPROVED, RUNNING, WAITING_RETRY, OUTCOME_UNKNOWN, DONE }

    public record ToolItem(String toolCallId, String tool, String argsRef, ToolStatus status, String execArgsRef,
                           String taskId, ApprovalMode mode, String role, String escalateTo, Long timeoutMillis,
                           Instant deadline, boolean escalated, String callId, boolean idempotent, int attempt,
                           Instant retryAt) implements JsonSerializable {

        ToolItem withStatus(ToolStatus s) {
            return new ToolItem(toolCallId, tool, argsRef, s, execArgsRef, taskId, mode, role, escalateTo,
                    timeoutMillis, deadline, escalated, callId, idempotent, attempt, retryAt);
        }
    }

    public record ActiveTurn(String turnId, String agentVersion, String promptId, String promptVersion, String model,
                             boolean usingFallback, String subjectId, ReplyTarget replyTo, Overrides overrides,
                             int modelCalls, int modelAttempt, int outputRetries, long inputTokens,
                             long outputTokens, BigDecimal cost, Phase phase, String inFlightCallId,
                             String inFlightRequestRef, String lastResponseRef, List<ToolItem> tools,
                             Instant retryAt, Instant startedAt) implements JsonSerializable {

        public ToolItem tool(String toolCallId) {
            for (ToolItem t : tools) if (t.toolCallId().equals(toolCallId)) return t;
            return null;
        }

        ActiveTurn with(Phase p) {
            return new ActiveTurn(turnId, agentVersion, promptId, promptVersion, model, usingFallback, subjectId,
                    replyTo, overrides, modelCalls, modelAttempt, outputRetries, inputTokens, outputTokens, cost, p,
                    inFlightCallId, inFlightRequestRef, lastResponseRef, tools, retryAt, startedAt);
        }

        ActiveTurn withTools(List<ToolItem> newTools, Phase p) {
            return new ActiveTurn(turnId, agentVersion, promptId, promptVersion, model, usingFallback, subjectId,
                    replyTo, overrides, modelCalls, modelAttempt, outputRetries, inputTokens, outputTokens, cost, p,
                    inFlightCallId, inFlightRequestRef, lastResponseRef, newTools, retryAt, startedAt);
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

    /** A finished turn, kept so a repeated request for the same turn id is answered from the record. */
    public record TurnRecord(String turnId, boolean completed, String outputRef, String failureKind, String message,
                             long inputTokens, long outputTokens, BigDecimal cost, String agentVersion, String model,
                             ReplyTarget replyTo, Instant at) implements JsonSerializable {}

    public static SessionState empty(String agentType, String sessionId) {
        return new SessionState(agentType, sessionId, List.of(), null, List.of(), 0, 0, BigDecimal.ZERO, false, null, 0);
    }

    public TurnRecord recentTurn(String turnId) {
        for (TurnRecord r : recentTurns) if (r.turnId().equals(turnId)) return r;
        return null;
    }

    /** Every payload id the entity may need in memory: history, the active turn's request, arguments and answer. */
    public Set<String> referencedPayloads() {
        Set<String> ids = new LinkedHashSet<>();
        for (HistoryItem h : history) ids.add(h.ref());
        if (turn != null) {
            if (turn.inFlightRequestRef() != null) ids.add(turn.inFlightRequestRef());
            if (turn.lastResponseRef() != null) ids.add(turn.lastResponseRef());
            for (ToolItem t : turn.tools()) {
                if (t.argsRef() != null) ids.add(t.argsRef());
                if (t.execArgsRef() != null) ids.add(t.execArgsRef());
            }
        }
        return ids;
    }

    private SessionState with(List<HistoryItem> h, ActiveTurn t) {
        return new SessionState(agentType, sessionId, h, t, recentTurns, inputTokens, outputTokens, cost, paused,
                pauseReason, seq);
    }

    private static List<HistoryItem> plus(List<HistoryItem> h, HistoryItem item) {
        List<HistoryItem> out = new ArrayList<>(h);
        out.add(item);
        return out;
    }

    public SessionState apply(SessionEvent event) {
        return switch (event) {
            case SessionEvent.TurnStarted e -> {
                ActiveTurn t = new ActiveTurn(e.turnId(), e.agentVersion(), e.promptId(), e.promptVersion(), e.model(),
                        false, e.subjectId(), e.replyTo(), e.overrides(), 0, 0, 0, 0, 0, BigDecimal.ZERO, Phase.READY,
                        null, null, null, List.of(), null, e.at());
                yield with(plus(history, new HistoryItem(ItemKind.USER, e.inputRef(), null, null, e.turnId())), t);
            }
            case SessionEvent.ModelCallStarted e -> {
                ActiveTurn t = turn;
                ActiveTurn nt = new ActiveTurn(t.turnId(), t.agentVersion(), t.promptId(), t.promptVersion(), t.model(),
                        t.usingFallback(), t.subjectId(), t.replyTo(), t.overrides(), t.modelCalls() + 1,
                        t.modelAttempt(), t.outputRetries(), t.inputTokens(), t.outputTokens(), t.cost(),
                        Phase.MODEL_IN_FLIGHT, e.callId(), e.requestRef(), t.lastResponseRef(), t.tools(), null,
                        t.startedAt());
                yield new SessionState(agentType, sessionId, history, nt, recentTurns, inputTokens, outputTokens, cost,
                        paused, pauseReason, seq + 1);
            }
            case SessionEvent.ModelCallFinished e -> {
                ActiveTurn t = turn;
                List<ToolItem> items = new ArrayList<>();
                for (SessionEvent.ToolCallRef r : e.toolCalls()) {
                    items.add(new ToolItem(r.toolCallId(), r.tool(), r.argsRef(), ToolStatus.PENDING, null, null, null,
                            null, null, null, null, false, null, false, 0, null));
                }
                Phase p = items.isEmpty() ? Phase.FINAL : Phase.TOOLS;
                ActiveTurn nt = new ActiveTurn(t.turnId(), t.agentVersion(), t.promptId(), t.promptVersion(), t.model(),
                        t.usingFallback(), t.subjectId(), t.replyTo(), t.overrides(), t.modelCalls(), 0,
                        t.outputRetries(), t.inputTokens() + e.inputTokens(), t.outputTokens() + e.outputTokens(),
                        t.cost().add(e.cost()), p, null, null, e.responseRef(), items, null, t.startedAt());
                yield new SessionState(agentType, sessionId,
                        plus(history, new HistoryItem(ItemKind.ASSISTANT, e.responseRef(), null, null, e.turnId())), nt,
                        recentTurns, inputTokens + e.inputTokens(), outputTokens + e.outputTokens(), cost.add(e.cost()),
                        paused, pauseReason, seq);
            }
            case SessionEvent.ModelCallFailed e -> {
                ActiveTurn t = turn;
                boolean fb = e.switchToFallback();
                ActiveTurn nt = new ActiveTurn(t.turnId(), t.agentVersion(), t.promptId(), t.promptVersion(),
                        fb ? e.fallbackModel() : t.model(), t.usingFallback() || fb, t.subjectId(), t.replyTo(),
                        t.overrides(), t.modelCalls(), fb ? 0 : t.modelAttempt() + 1, t.outputRetries(),
                        t.inputTokens(), t.outputTokens(), t.cost(), Phase.READY, null, null, t.lastResponseRef(),
                        t.tools(), e.retryAt(), t.startedAt());
                yield with(history, nt);
            }
            case SessionEvent.HistorySummarised e -> {
                List<HistoryItem> kept = new ArrayList<>();
                kept.add(new HistoryItem(ItemKind.SUMMARY, e.summaryRef(), null, null, e.turnId()));
                kept.addAll(history.subList(Math.min(e.replacedItems(), history.size()), history.size()));
                ActiveTurn t = turn;
                ActiveTurn nt = t == null ? null : new ActiveTurn(t.turnId(), t.agentVersion(), t.promptId(),
                        t.promptVersion(), t.model(), t.usingFallback(), t.subjectId(), t.replyTo(), t.overrides(),
                        t.modelCalls(), t.modelAttempt(), t.outputRetries(), t.inputTokens() + e.inputTokens(),
                        t.outputTokens() + e.outputTokens(), t.cost().add(e.cost()), t.phase(), t.inFlightCallId(),
                        t.inFlightRequestRef(), t.lastResponseRef(), t.tools(), t.retryAt(), t.startedAt());
                yield new SessionState(agentType, sessionId, kept, nt, recentTurns, inputTokens + e.inputTokens(),
                        outputTokens + e.outputTokens(), cost.add(e.cost()), paused, pauseReason, seq);
            }
            case SessionEvent.OutputRejected e -> {
                ActiveTurn t = turn;
                ActiveTurn nt = new ActiveTurn(t.turnId(), t.agentVersion(), t.promptId(), t.promptVersion(), t.model(),
                        t.usingFallback(), t.subjectId(), t.replyTo(), t.overrides(), t.modelCalls(), 0,
                        t.outputRetries() + 1, t.inputTokens(), t.outputTokens(), t.cost(), Phase.READY, null, null,
                        t.lastResponseRef(), List.of(), null, t.startedAt());
                yield with(plus(history, new HistoryItem(ItemKind.FEEDBACK, e.feedbackRef(), null, null, e.turnId())), nt);
            }
            case SessionEvent.ApprovalRequested e -> {
                ToolItem i = turn.tool(e.toolCallId());
                ToolItem ni = new ToolItem(i.toolCallId(), i.tool(), i.argsRef(), ToolStatus.AWAITING_APPROVAL, null,
                        e.taskId(), e.mode(), e.role(), e.escalateTo(), e.timeoutMillis(), e.deadline(), false, null,
                        false, 0, null);
                yield with(history, turn.replaceTool(ni));
            }
            case SessionEvent.ApprovalEscalated e -> {
                ToolItem i = turn.tool(e.toolCallId());
                ToolItem ni = new ToolItem(i.toolCallId(), i.tool(), i.argsRef(), i.status(), i.execArgsRef(),
                        i.taskId(), i.mode(), e.role(), i.escalateTo(), i.timeoutMillis(), e.deadline(), true,
                        i.callId(), i.idempotent(), i.attempt(), i.retryAt());
                yield with(history, turn.replaceTool(ni));
            }
            case SessionEvent.ApprovalDecided e -> {
                ToolItem i = turn.tool(e.toolCallId());
                boolean runs = e.decision() == Decision.Kind.APPROVE || e.decision() == Decision.Kind.EDIT_AND_APPROVE;
                if (runs) {
                    ToolItem ni = new ToolItem(i.toolCallId(), i.tool(), i.argsRef(), ToolStatus.APPROVED,
                            e.execArgsRef(), i.taskId(), i.mode(), i.role(), i.escalateTo(), i.timeoutMillis(),
                            null, i.escalated(), null, false, 0, null);
                    yield with(history, turn.replaceTool(ni));
                }
                yield with(plus(history, new HistoryItem(ItemKind.TOOL, e.resultRef(), i.toolCallId(), i.tool(),
                        e.turnId())), turn.replaceTool(i.withStatus(ToolStatus.DONE)));
            }
            case SessionEvent.ToolCallStarted e -> {
                ToolItem i = turn.tool(e.toolCallId());
                ToolItem ni = new ToolItem(i.toolCallId(), i.tool(), i.argsRef(), ToolStatus.RUNNING, e.execArgsRef(),
                        i.taskId(), i.mode(), i.role(), i.escalateTo(), i.timeoutMillis(), i.deadline(), i.escalated(),
                        e.callId(), e.idempotent(), e.attempt(), null);
                yield with(history, turn.replaceTool(ni));
            }
            case SessionEvent.ToolCallFinished e -> {
                ToolItem i = turn.tool(e.toolCallId());
                yield with(plus(history, new HistoryItem(ItemKind.TOOL, e.resultRef(), i.toolCallId(), i.tool(),
                        e.turnId())), turn.replaceTool(i.withStatus(ToolStatus.DONE)));
            }
            case SessionEvent.ToolCallFailed e -> {
                if (!e.willRetry()) yield this;
                ToolItem i = turn.tool(e.toolCallId());
                ToolItem ni = new ToolItem(i.toolCallId(), i.tool(), i.argsRef(), ToolStatus.WAITING_RETRY,
                        i.execArgsRef(), i.taskId(), i.mode(), i.role(), i.escalateTo(), i.timeoutMillis(),
                        i.deadline(), i.escalated(), i.callId(), i.idempotent(), i.attempt() + 1, e.retryAt());
                yield with(history, turn.replaceTool(ni));
            }
            case SessionEvent.ToolOutcomeUnknown e -> {
                ToolItem i = turn.tool(e.toolCallId());
                ToolItem ni = new ToolItem(i.toolCallId(), i.tool(), i.argsRef(), ToolStatus.OUTCOME_UNKNOWN,
                        i.execArgsRef(), e.taskId(), i.mode(), i.role(), i.escalateTo(), i.timeoutMillis(),
                        i.deadline(), i.escalated(), i.callId(), i.idempotent(), i.attempt(), null);
                yield with(history, turn.replaceTool(ni));
            }
            case SessionEvent.ToolOutcomeResolved e -> {
                ToolItem i = turn.tool(e.toolCallId());
                yield switch (e.decision()) {
                    case RETRY -> with(history, turn.replaceTool(new ToolItem(i.toolCallId(), i.tool(), i.argsRef(),
                            ToolStatus.APPROVED, i.execArgsRef(), i.taskId(), i.mode(), i.role(), i.escalateTo(),
                            i.timeoutMillis(), i.deadline(), i.escalated(), i.callId(), i.idempotent(),
                            i.attempt() + 1, null)));
                    case MARK_DONE -> with(plus(history, new HistoryItem(ItemKind.TOOL, e.resultRef(), i.toolCallId(),
                            i.tool(), e.turnId())), turn.replaceTool(i.withStatus(ToolStatus.DONE)));
                    default -> this;
                };
            }
            case SessionEvent.BudgetExceeded e -> this;
            case SessionEvent.TurnCompleted e -> finish(new TurnRecord(e.turnId(), true, e.outputRef(), null, null,
                    e.inputTokens(), e.outputTokens(), e.cost(), e.agentVersion(), e.model(), turn.replyTo(), e.at()));
            case SessionEvent.TurnFailed e -> finish(new TurnRecord(e.turnId(), false, null, e.failureKind(),
                    e.message(), e.inputTokens(), e.outputTokens(), e.cost(),
                    turn == null ? null : turn.agentVersion(), turn == null ? null : turn.model(),
                    turn == null ? new ReplyTarget.None() : turn.replyTo(), e.at()));
            case SessionEvent.SessionPaused e -> new SessionState(agentType, sessionId, history, turn, recentTurns,
                    inputTokens, outputTokens, cost, true, e.reason(), seq);
            case SessionEvent.SessionResumed e -> new SessionState(agentType, sessionId, history, turn, recentTurns,
                    inputTokens, outputTokens, cost, false, null, seq);
        };
    }

    private SessionState finish(TurnRecord record) {
        List<TurnRecord> recent = new ArrayList<>(recentTurns);
        recent.add(record);
        if (recent.size() > RECENT_TURNS_KEPT) recent = recent.subList(recent.size() - RECENT_TURNS_KEPT, recent.size());
        return new SessionState(agentType, sessionId, history, null, List.copyOf(recent), inputTokens, outputTokens,
                cost, paused, pauseReason, seq);
    }
}
