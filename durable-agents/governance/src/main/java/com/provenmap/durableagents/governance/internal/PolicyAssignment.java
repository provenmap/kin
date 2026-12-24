package com.provenmap.durableagents.governance.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.participant.AssignmentPolicy;
import com.provenmap.durableagents.participant.ParticipantId;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * The assignment policy the runtime uses: the live policy's kinds for the workflow or node when it sets any,
 * otherwise the application's. Either way the node's own {@code assignTo.kinds} still limit the choice.
 */
public final class PolicyAssignment implements AssignmentPolicy {

    private final AssignmentPolicy app;
    private final java.util.function.Supplier<com.provenmap.durableagents.governance.Policy> cache;

    public PolicyAssignment(AssignmentPolicy app, java.util.function.Supplier<com.provenmap.durableagents.governance.Policy> cache) {
        this.app = app == null ? AssignmentPolicy.AS_DECLARED : app;
        this.cache = cache;
    }

    @Override
    public Set<ParticipantId.Kind> allowedKinds(String workflowId, String nodeId, JsonNode input) {
        List<String> kinds = cache.get().assignmentOf(workflowId, nodeId);
        if (kinds == null) return app.allowedKinds(workflowId, nodeId, input);
        Set<ParticipantId.Kind> out = EnumSet.noneOf(ParticipantId.Kind.class);
        for (String k : kinds) out.add(ParticipantId.Kind.of(k));
        return out;
    }
}
