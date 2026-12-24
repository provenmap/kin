package com.provenmap.durableagents.agent;

import java.time.Duration;
import java.util.function.Consumer;

/**
 * Options for one {@link com.provenmap.durableagents.Agents#ask} call.
 *
 * @param subjectId the customer or other data subject the conversation concerns; payloads are erased by it
 * @param timeout   how long the returned future waits; the turn itself carries on after a timeout
 */
public record AskOptions(String subjectId, String turnId, Overrides overrides, Duration timeout,
                         Consumer<String> onToken, Runnable onDiscardPartial,
                         Consumer<AgentReply.ApprovalPending> onApprovalPending) {

    public static AskOptions defaults() {
        return new AskOptions(null, null, Overrides.NONE, Duration.ofMinutes(5), t -> {}, () -> {}, a -> {});
    }

    public AskOptions subject(String id) {
        return new AskOptions(id, turnId, overrides, timeout, onToken, onDiscardPartial, onApprovalPending);
    }

    public AskOptions turnId(String id) {
        return new AskOptions(subjectId, id, overrides, timeout, onToken, onDiscardPartial, onApprovalPending);
    }

    public AskOptions overrides(Overrides o) {
        return new AskOptions(subjectId, turnId, o, timeout, onToken, onDiscardPartial, onApprovalPending);
    }

    public AskOptions timeout(Duration d) {
        return new AskOptions(subjectId, turnId, overrides, d, onToken, onDiscardPartial, onApprovalPending);
    }

    public AskOptions onToken(Consumer<String> c) {
        return new AskOptions(subjectId, turnId, overrides, timeout, c, onDiscardPartial, onApprovalPending);
    }

    public AskOptions onDiscardPartial(Runnable r) {
        return new AskOptions(subjectId, turnId, overrides, timeout, onToken, r, onApprovalPending);
    }

    public AskOptions onApprovalPending(Consumer<AgentReply.ApprovalPending> c) {
        return new AskOptions(subjectId, turnId, overrides, timeout, onToken, onDiscardPartial, c);
    }
}
