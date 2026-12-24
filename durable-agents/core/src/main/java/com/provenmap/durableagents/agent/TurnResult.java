package com.provenmap.durableagents.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.internal.JsonSerializable;

import java.math.BigDecimal;

/**
 * The outcome of one agent turn.
 *
 * @param output      the structured output, or {@code {"text": ...}} for a free-text answer; null on failure
 * @param failureKind on failure: MODEL_FAILURE, TOOL_FAILURE, BUDGET, INVALID_OUTPUT, GUARDRAIL, STEP_LIMIT,
 *                    ERASED, BUSY, OPERATOR, CANCELLED, CALL_REFUSED or HANDED_OFF
 * @param delegatedCost what the agents this turn called spent, not counted in {@code cost}
 */
public record TurnResult(String agentType, String sessionId, String turnId, Status status, JsonNode output,
                         String failureKind, String message, long inputTokens, long outputTokens, BigDecimal cost,
                         String agentVersion, String model, BigDecimal delegatedCost) implements JsonSerializable {

    public enum Status { COMPLETED, FAILED, CANCELLED }

    public TurnResult {
        delegatedCost = delegatedCost == null ? BigDecimal.ZERO : delegatedCost;
    }

    public TurnResult(String agentType, String sessionId, String turnId, Status status, JsonNode output,
                      String failureKind, String message, long inputTokens, long outputTokens, BigDecimal cost,
                      String agentVersion, String model) {
        this(agentType, sessionId, turnId, status, output, failureKind, message, inputTokens, outputTokens, cost,
                agentVersion, model, BigDecimal.ZERO);
    }

    /** Everything this turn cost: its own model calls and the agents it called. */
    public BigDecimal totalCost() {
        return cost == null ? delegatedCost : cost.add(delegatedCost);
    }

    public boolean completed() {
        return status == Status.COMPLETED;
    }

    /** The answer text, for a free-text answer; null otherwise. */
    public String text() {
        return output != null && output.has("text") && output.size() == 1 ? output.get("text").asText() : null;
    }
}
