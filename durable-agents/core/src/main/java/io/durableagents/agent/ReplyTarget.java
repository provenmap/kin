package io.durableagents.agent;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.durableagents.internal.JsonSerializable;
import org.apache.pekko.actor.typed.ActorRef;

/** Where a session sends a turn's tokens and result. Persisted with the turn, so it survives recovery. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes({
        @JsonSubTypes.Type(value = ReplyTarget.None.class, name = "none"),
        @JsonSubTypes.Type(value = ReplyTarget.ToActor.class, name = "actor"),
        @JsonSubTypes.Type(value = ReplyTarget.ToWorkflow.class, name = "workflow")})
public sealed interface ReplyTarget extends JsonSerializable {

    record None() implements ReplyTarget {}

    record ToActor(ActorRef<AgentReply> ref) implements ReplyTarget {}

    record ToWorkflow(String instanceId, String stepKey, int attempt) implements ReplyTarget {}
}
