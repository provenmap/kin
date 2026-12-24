package com.provenmap.durableagents.agent;

import com.provenmap.durableagents.internal.JsonSerializable;

/** Messages a session sends to the actor that asked it something. */
public sealed interface AgentReply extends JsonSerializable {

    /** Model output as it arrives. Tokens are not persisted one by one. */
    record Token(String turnId, String callId, String text) implements AgentReply {}

    /** The node failed mid-stream and the call is being made again: discard the partial text of this call. */
    record DiscardPartial(String turnId, String callId) implements AgentReply {}

    /** The turn is paused until a person decides on a tool call. */
    record ApprovalPending(String turnId, String taskId, String tool) implements AgentReply {}

    /** The turn finished, successfully or not. */
    record Finished(TurnResult result) implements AgentReply {}
}
