package com.provenmap.durableagents.hook;

/** The points in a turn where hooks run. */
public enum HookPoint {
    /** Before the turn is recorded: change the input, or refuse the turn. */
    TURN_START,
    /** Before each model call: add context or trim, or refuse the call (the turn fails). */
    BEFORE_MODEL_CALL,
    /** After each model call: refuse the reply (the turn fails). */
    AFTER_MODEL_CALL,
    /** Before a tool or agent call: allow, deny with a message to the model, change the arguments, or ask a person. */
    BEFORE_TOOL_CALL,
    /** After a tool call: change the result before the model sees it. */
    AFTER_TOOL_CALL,
    /** Before the final answer is accepted: pass, reject and retry, or block. */
    BEFORE_OUTPUT,
    /** After the turn ended; can't change anything. */
    TURN_END,
    /** After a person decided an approval; can't change anything. */
    APPROVAL_DECIDED,
    /** After the model loaded an on-demand skill; can't change anything. */
    SKILL_LOADED;

    /** True for points whose hooks run from the most specific to the most general. */
    public boolean runsInnerFirst() {
        return this == AFTER_MODEL_CALL || this == AFTER_TOOL_CALL || this == TURN_END;
    }

    /** True for points where a failed hook stops the action by default. */
    public boolean failsClosedByDefault() {
        return this == BEFORE_TOOL_CALL || this == BEFORE_OUTPUT;
    }
}
