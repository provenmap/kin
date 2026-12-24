package com.provenmap.durableagents.agent;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Checks an agent's final output before it is accepted. A rejected output is sent back to the model
 * with the reason and retried; a blocked output fails the turn.
 */
@FunctionalInterface
public interface Guardrail {

    record Result(Outcome outcome, String reason) {
        public static Result pass() {
            return new Result(Outcome.PASS, null);
        }

        public static Result reject(String reason) {
            return new Result(Outcome.REJECT, reason);
        }

        public static Result block(String reason) {
            return new Result(Outcome.BLOCK, reason);
        }
    }

    enum Outcome { PASS, REJECT, BLOCK }

    /** @param output the structured output, or {@code {"text": ...}} for free text */
    Result check(String agentType, JsonNode output);
}
