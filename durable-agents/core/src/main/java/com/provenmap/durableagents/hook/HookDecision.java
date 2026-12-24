package com.provenmap.durableagents.hook;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * What a hook decided. Which kinds a point accepts:
 * <ul>
 *   <li>{@link HookPoint#TURN_START}: PROCEED, REPLACE (the input), REFUSE</li>
 *   <li>{@link HookPoint#BEFORE_MODEL_CALL}: PROCEED, ADD_CONTEXT (system text), REFUSE</li>
 *   <li>{@link HookPoint#AFTER_MODEL_CALL}: PROCEED, REFUSE</li>
 *   <li>{@link HookPoint#BEFORE_TOOL_CALL}: PROCEED, REPLACE (the arguments), DENY, ASK</li>
 *   <li>{@link HookPoint#AFTER_TOOL_CALL}: PROCEED, REPLACE (the result)</li>
 *   <li>{@link HookPoint#BEFORE_OUTPUT}: PROCEED, REJECT, BLOCK</li>
 * </ul>
 * Any other kind is treated as PROCEED and noted in the record.
 */
public record HookDecision(Kind kind, JsonNode value, String text, String role) {

    public enum Kind { PROCEED, REPLACE, ADD_CONTEXT, REFUSE, DENY, ASK, REJECT, BLOCK }

    private static final HookDecision PROCEED = new HookDecision(Kind.PROCEED, null, null, null);

    public static HookDecision proceed() {
        return PROCEED;
    }

    /** Replaces the input, the arguments or the result with {@code value}. */
    public static HookDecision replace(JsonNode value, String reason) {
        return new HookDecision(Kind.REPLACE, value, reason, null);
    }

    /** Adds text to the system prompt of this model call. */
    public static HookDecision addContext(String text) {
        return new HookDecision(Kind.ADD_CONTEXT, null, text, null);
    }

    /** Refuses the turn or the model call; the turn fails with kind HOOK. */
    public static HookDecision refuse(String reason) {
        return new HookDecision(Kind.REFUSE, null, reason, null);
    }

    /** Denies a tool call; the model gets {@code message} as the tool's result. */
    public static HookDecision deny(String message) {
        return new HookDecision(Kind.DENY, null, message, null);
    }

    /** A person in {@code role} must approve the tool call first. */
    public static HookDecision ask(String role, String reason) {
        return new HookDecision(Kind.ASK, null, reason, role);
    }

    /** Rejects the final answer; the model is asked again with the reason. */
    public static HookDecision reject(String reason) {
        return new HookDecision(Kind.REJECT, null, reason, null);
    }

    /** Blocks the final answer; the turn fails. */
    public static HookDecision block(String reason) {
        return new HookDecision(Kind.BLOCK, null, reason, null);
    }

    public boolean proceeds() {
        return kind == Kind.PROCEED;
    }
}
