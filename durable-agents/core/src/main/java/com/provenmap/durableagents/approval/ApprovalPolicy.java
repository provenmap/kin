package com.provenmap.durableagents.approval;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.json.Json;

/**
 * The application's policy, read at the time of each tool call, so limits and autonomy levels change
 * without a new agent version. The default returns the rule each agent declares.
 */
public interface ApprovalPolicy {

    ApprovalPolicy DECLARED = new ApprovalPolicy() {};

    /** The rule for this call. {@code declared} is the rule in the agent definition. */
    default ApprovalRule ruleFor(String agentType, String toolName, ApprovalRule declared) {
        return declared;
    }

    /** Limits an {@link ApprovalMode#ASK_ABOVE_LIMIT} condition may read as {@code limits}. */
    default JsonNode limits(String agentType) {
        return Json.object();
    }
}
