package io.durableagents.agent.internal;

import io.durableagents.agent.Overrides;
import io.durableagents.agent.ReplyTarget;
import io.durableagents.approval.ApprovalMode;
import io.durableagents.approval.Decision;
import io.durableagents.internal.JsonSerializable;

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
                       Instant at) implements SessionEvent {}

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
                             Instant at) implements SessionEvent {}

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
}
