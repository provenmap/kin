package com.provenmap.durableagents.agent.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.agent.Overrides;
import com.provenmap.durableagents.agent.ReplyTarget;
import com.provenmap.durableagents.approval.Decision;
import com.provenmap.durableagents.internal.JsonSerializable;
import com.provenmap.durableagents.model.ModelRequest;
import com.provenmap.durableagents.model.ModelResponse;
import com.provenmap.durableagents.payload.PayloadStore;
import org.apache.pekko.actor.typed.ActorRef;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Messages an agent session entity accepts. The ones after the first block are sent only by the entity to itself. */
public sealed interface SessionCommand extends JsonSerializable {

    /** Starts a turn. A turn id already completed is answered again from the record, never re-run. */
    record StartTurn(String turnId, JsonNode input, String subjectId, ReplyTarget replyTo, Overrides overrides,
                     com.provenmap.durableagents.agent.CallContext callContext) implements SessionCommand {
        public StartTurn(String turnId, JsonNode input, String subjectId, ReplyTarget replyTo, Overrides overrides) {
            this(turnId, input, subjectId, replyTo, overrides, null);
        }
    }

    /** Ends the turn if it is still running, with status CANCELLED, and cancels the agent calls it has open. */
    record CancelTurn(String turnId, String by, String reason) implements SessionCommand {}

    /** The answer of an agent this session called; sent by the called session. */
    record AgentCallFinished(String turnId, String toolCallId, String callId,
                             com.provenmap.durableagents.agent.TurnResult result) implements SessionCommand {}

    record Decide(String toolCallId, Decision decision, ActorRef<DecisionAck> replyTo) implements SessionCommand {}

    record PauseSession(String by) implements SessionCommand {}

    record ResumeSession(String by) implements SessionCommand {}

    /** Sent by the agent type's control entity when the type is resumed. */
    record Wake() implements SessionCommand {}

    record GetView(ActorRef<SessionView> replyTo) implements SessionCommand {}

    /** Throws inside the entity, for tests and demos of recovery. Ignored unless enabled in config. */
    record SimulateCrash() implements SessionCommand {}

    record DecisionAck(boolean accepted, String message) implements JsonSerializable {}

    record TurnSummary(String turnId, String status, String failureKind, long inputTokens, long outputTokens,
                       BigDecimal cost, String agentVersion, String model, Instant at) implements JsonSerializable {}

    record PendingDecision(String toolCallId, String tool, String taskId, String status) implements JsonSerializable {}

    record SessionView(String agentType, String sessionId, String activeTurnId, String phase, int historyItems,
                       long inputTokens, long outputTokens, BigDecimal cost, boolean paused,
                       List<PendingDecision> pending, List<TurnSummary> recentTurns) implements JsonSerializable {}

    // ---- sent by the entity to itself; never leave the node ----

    record BudgetChecked(String callId, ModelRequest request, BudgetEntity.Reservation reservation, Throwable error,
                         long estimatedTokens, BigDecimal estimatedCost) implements SessionCommand {}

    record ModelReplied(String callId, ModelResponse response, Throwable error) implements SessionCommand {}

    record SummaryReplied(String turnId, int replacedItems, ModelResponse response, Throwable error)
            implements SessionCommand {}

    record ToolReplied(String toolCallId, String callId, JsonNode result, Throwable error) implements SessionCommand {}

    record Stored(List<PayloadStore.Payload> payloads, List<SessionEvent> events, Consumer<SessionState> after,
                  Throwable error, int attempt) implements SessionCommand {}

    record StoreAgain(List<PayloadStore.Payload> payloads, List<SessionEvent> events, Consumer<SessionState> after,
                      int attempt) implements SessionCommand {}

    record Hydrated(Map<String, JsonNode> loaded, Set<String> requested, Throwable error) implements SessionCommand {}

    record Redeliver(SessionState.TurnRecord record, JsonNode output, ReplyTarget target) implements SessionCommand {}

    record RetryTick() implements SessionCommand {}

    record ApprovalTimeout(String toolCallId, Instant deadline) implements SessionCommand {}

    record Idle() implements SessionCommand {}

    record AgentCallTimedOut(String toolCallId, String callId) implements SessionCommand {}

    /** The hooks of one point have run; {@code then} carries on with their outcome. */
    record HooksRan(Object outcome, Throwable error, java.util.function.Consumer<Object> then) implements SessionCommand {}
}
