package com.provenmap.durableagents.participant;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Set;

/**
 * Which kinds of participant may take a task node's task, decided when the task is assigned. This is where
 * autonomy levels live: allowing {@link ParticipantId.Kind#AGENT} for small amounts moves those tasks to an agent
 * without changing the spec. The result is intersected with the node's own {@code assignTo.kinds}.
 */
@FunctionalInterface
public interface AssignmentPolicy {

    Set<ParticipantId.Kind> allowedKinds(String workflowId, String nodeId, JsonNode input);

    /** Whatever the node allows. */
    AssignmentPolicy AS_DECLARED = (w, n, in) -> Set.of(ParticipantId.Kind.values());

    /** People and robots, never agents: the usual setting before agents are trusted with a kind of task. */
    AssignmentPolicy NO_AGENTS = (w, n, in) -> Set.of(ParticipantId.Kind.PERSON, ParticipantId.Kind.ROBOT);

    /** People only, whatever the node allows. Robot task nodes then fall back to their role inbox. */
    AssignmentPolicy PEOPLE_ONLY = (w, n, in) -> Set.of(ParticipantId.Kind.PERSON);
}
