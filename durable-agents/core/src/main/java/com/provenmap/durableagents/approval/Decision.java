package com.provenmap.durableagents.approval;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.internal.JsonSerializable;

/**
 * A person's decision on a human task: an approval, a proposal, a tool call whose outcome is unknown,
 * or a workflow's human task node.
 *
 * @param data for {@link Kind#EDIT_AND_APPROVE}: the edited arguments; for {@link Kind#COMPLETE} and
 *             {@link Kind#MARK_DONE}: the result to record
 */
public record Decision(Kind kind, JsonNode data, String note, String decidedBy) implements JsonSerializable {

    public enum Kind {
        /** Approve the proposed tool call as it is. */
        APPROVE,
        /** Approve the call with edited arguments. */
        EDIT_AND_APPROVE,
        /** Refuse. The reason goes back to the model as the tool's result. */
        REJECT,
        /** For a proposal: the human performed the action themselves. */
        PERFORMED,
        /** For an unknown outcome: the call did take effect; {@code data} is its result. */
        MARK_DONE,
        /** For an unknown outcome: the call did not take effect; run it again. */
        RETRY,
        /** For an unknown outcome: stop the turn or step with a failure. */
        FAIL,
        /** For a workflow human task: the task is done; {@code data} is its output. */
        COMPLETE
    }

    public static Decision approve(String by) {
        return new Decision(Kind.APPROVE, null, null, by);
    }

    public static Decision edit(JsonNode args, String by) {
        return new Decision(Kind.EDIT_AND_APPROVE, args, null, by);
    }

    public static Decision reject(String reason, String by) {
        return new Decision(Kind.REJECT, null, reason, by);
    }

    public static Decision performed(String note, String by) {
        return new Decision(Kind.PERFORMED, null, note, by);
    }

    public static Decision complete(JsonNode output, String by) {
        return new Decision(Kind.COMPLETE, output, null, by);
    }

    public static Decision markDone(JsonNode result, String by) {
        return new Decision(Kind.MARK_DONE, result, null, by);
    }

    public static Decision retry(String by) {
        return new Decision(Kind.RETRY, null, null, by);
    }

    public static Decision fail(String reason, String by) {
        return new Decision(Kind.FAIL, null, reason, by);
    }
}
