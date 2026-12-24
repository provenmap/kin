package com.provenmap.durableagents.agent;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.provenmap.durableagents.internal.JsonSerializable;
import org.apache.pekko.actor.typed.ActorRef;

/** Where a session sends a turn's tokens and result. Persisted with the turn, so it survives recovery. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes({
        @JsonSubTypes.Type(value = ReplyTarget.None.class, name = "none"),
        @JsonSubTypes.Type(value = ReplyTarget.ToActor.class, name = "actor"),
        @JsonSubTypes.Type(value = ReplyTarget.ToWorkflow.class, name = "workflow"),
        @JsonSubTypes.Type(value = ReplyTarget.ToSession.class, name = "session")})
public sealed interface ReplyTarget extends JsonSerializable {

    record None() implements ReplyTarget {}

    record ToActor(ActorRef<AgentReply> ref) implements ReplyTarget {}

    record ToWorkflow(String instanceId, String stepKey, int attempt) implements ReplyTarget {}

    /** Another agent's session, waiting for this turn as the result of one of its tool calls. */
    record ToSession(String agentType, String sessionId, String turnId, String toolCallId, String callId)
            implements ReplyTarget {}
}
