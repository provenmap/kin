package io.durableagents.agent;

import com.fasterxml.jackson.databind.JsonNode;
import io.durableagents.internal.JsonSerializable;

import java.math.BigDecimal;

/**
 * The outcome of one agent turn.
 *
 * @param output      the structured output, or {@code {"text": ...}} for a free-text answer; null on failure
 * @param failureKind on failure: MODEL_FAILURE, TOOL_FAILURE, BUDGET, INVALID_OUTPUT, GUARDRAIL, STEP_LIMIT,
 *                    ERASED, BUSY or OPERATOR
 */
public record TurnResult(String agentType, String sessionId, String turnId, Status status, JsonNode output,
                         String failureKind, String message, long inputTokens, long outputTokens, BigDecimal cost,
                         String agentVersion, String model) implements JsonSerializable {

    public enum Status { COMPLETED, FAILED }

    public boolean completed() {
        return status == Status.COMPLETED;
    }

    /** The answer text, for a free-text answer; null otherwise. */
    public String text() {
        return output != null && output.has("text") && output.size() == 1 ? output.get("text").asText() : null;
    }
}
