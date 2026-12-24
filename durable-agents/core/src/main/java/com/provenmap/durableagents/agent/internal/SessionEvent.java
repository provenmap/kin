package com.provenmap.durableagents.agent.internal;

import com.provenmap.durableagents.agent.Overrides;
import com.provenmap.durableagents.agent.ReplyTarget;
import com.provenmap.durableagents.approval.ApprovalMode;
import com.provenmap.durableagents.approval.Decision;
import com.provenmap.durableagents.internal.JsonSerializable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Events of an agent session. Text that can hold personal data is in the payload store; events carry
 * the payload id and its hash (durability rule 7). Every model call names the agent version, prompt
 * version and model used (rule 5).
 */
public sealed interface SessionEvent extends JsonSerializable {

    String turnId();

    Instant at();

    record TurnStarted(String turnId, String agentVersion, String promptId, String promptVersion, String model,
                       String inputRef, String inputHash, String subjectId, ReplyTarget replyTo, Overrides overrides,
                       Instant at, com.provenmap.durableagents.agent.CallContext callContext, List<String> skills)
            implements SessionEvent {
        /** @param skills the skills the agent version ran with, as {@code id@version} */
        public TurnStarted {
            skills = skills == null ? List.of() : List.copyOf(skills);
        }
    }

    record ModelCallStarted(String turnId, String callId, String model, String agentVersion, String promptVersion,
                            String requestRef, String requestHash, int attempt, Instant at) implements SessionEvent {}

    record ToolCallRef(String toolCallId, String tool, String argsRef, String argsHash) implements JsonSerializable {}

    record ModelCallFinished(String turnId, String callId, String responseRef, String responseHash,
                             List<ToolCallRef> toolCalls, long inputTokens, long outputTokens, BigDecimal cost,
                             String model, Instant at) implements SessionEvent {}

    record ModelCallFailed(String turnId, String callId, String errorKind, String message, boolean willRetry,
                           boolean switchToFallback, String fallbackModel, Instant retryAt, Instant at)
            implements SessionEvent {}

    record HistorySummarised(String turnId, String summaryRef, String summaryHash, int replacedItems,
                             long inputTokens, long outputTokens, BigDecimal cost, String model, Instant at)
            implements SessionEvent {}

    record OutputRejected(String turnId, String reason, String feedbackRef, String feedbackHash, Instant at)
            implements SessionEvent {}

    record ApprovalRequested(String turnId, String toolCallId, String tool, String taskId, ApprovalMode mode,
                             String role, String escalateTo, Long timeoutMillis, Instant deadline, String detailsRef,
                             Instant at, String execArgsRef) implements SessionEvent {}

    record ApprovalEscalated(String turnId, String toolCallId, String role, Instant deadline, Instant at)
            implements SessionEvent {}

    record ApprovalDecided(String turnId, String toolCallId, Decision.Kind decision, String decidedBy, String note,
                           String execArgsRef, String resultRef, String resultHash, Instant at)
            implements SessionEvent {}

    record ToolCallStarted(String turnId, String toolCallId, String callId, String tool, String idempotencyKey,
                           boolean idempotent, String execArgsRef, int attempt, Instant at) implements SessionEvent {}

    record ToolCallFinished(String turnId, String toolCallId, String callId, String tool, String resultRef,
                            String resultHash, boolean isError, Instant at) implements SessionEvent {}

    record ToolCallFailed(String turnId, String toolCallId, String callId, String tool, String kind, String message,
                          boolean willRetry, Instant retryAt, Instant at) implements SessionEvent {}

    record ToolOutcomeUnknown(String turnId, String toolCallId, String callId, String tool, String taskId,
                              String detailsRef, String reason, Instant at) implements SessionEvent {}

    record ToolOutcomeResolved(String turnId, String toolCallId, Decision.Kind decision, String decidedBy,
                               String resultRef, String resultHash, Instant at) implements SessionEvent {}

    /** A control event: the session stopped because a budget ran out. */
    record BudgetExceeded(String turnId, String scope, String message, Instant at) implements SessionEvent {}

    record TurnCompleted(String turnId, String outputRef, String outputHash, long inputTokens, long outputTokens,
                         BigDecimal cost, String agentVersion, String model, Instant at) implements SessionEvent {}

    record TurnFailed(String turnId, String failureKind, String message, long inputTokens, long outputTokens,
                      BigDecimal cost, Instant at) implements SessionEvent {}

    record SessionPaused(String turnId, String by, String reason, Instant at) implements SessionEvent {}

    record SessionResumed(String turnId, String by, Instant at) implements SessionEvent {}

    /**
     * A hook changed or stopped something. Recorded with the action it affected, so a replay sees what the run saw.
     *
     * @param decision  the hook's decision kind, or FAILED_OPEN / FAILED_CLOSED when the hook failed
     * @param beforeRef the value before the change (arguments, result or input), when the hook replaced one
     * @param afterRef  the value after the change
     */
    record HookApplied(String turnId, String hookId, String hookVersion, String point, String decision, String text,
                       String toolCallId, String beforeRef, String afterRef, Instant at) implements SessionEvent {}

    /**
     * A tool call that calls another agent has started that agent's turn. Its answer is recorded as an ordinary
     * {@link ToolCallFinished}, so history and replay treat it as any tool result.
     *
     * @param mode        CALL or START
     * @param timeoutAt   when the caller stops waiting (CALL only)
     * @param inputRef    the called turn's input, kept so the call can be sent again after a crash
     * @param callContext the chain and limits sent with the call
     */
    record AgentCallStarted(String turnId, String toolCallId, String callId, String tool, String agentType,
                            String sessionId, String childTurnId, String mode, Instant timeoutAt, String inputRef,
                            com.provenmap.durableagents.agent.CallContext callContext, Instant at)
            implements SessionEvent {}

    /**
     * What a called agent spent, added to the caller's session as delegated cost, and to the turn that made the
     * call when {@code toolCallId} is set (a CALL); a START call's answer arrives later and counts for the session only.
     */
    record DelegatedCostAdded(String turnId, String toolCallId, long inputTokens, long outputTokens, BigDecimal cost,
                              Instant at) implements SessionEvent {}

    /**
     * The turn handed its conversation to another agent and ended. The other agent answers the turn's reply target.
     * The tool call's result, saying where the conversation went, is in {@code resultRef}.
     */
    record TurnHandedOff(String turnId, String toolCallId, String tool, String agentType, String sessionId,
                         String childTurnId, String resultRef, String resultHash, long inputTokens, long outputTokens,
                         BigDecimal cost, Instant at) implements SessionEvent {}

    record TurnCancelled(String turnId, String by, String reason, long inputTokens, long outputTokens, BigDecimal cost,
                         Instant at) implements SessionEvent {}

    /**
     * The answer of an agent started with mode START arrived. It joins the history at once when no turn is running,
     * or when the running turn ends.
     *
     * @param turnId the turn that started the call
     */
    record AgentResultArrived(String turnId, String callId, String agentType, String resultRef, String resultHash,
                              boolean wake, Instant at) implements SessionEvent {}
}
