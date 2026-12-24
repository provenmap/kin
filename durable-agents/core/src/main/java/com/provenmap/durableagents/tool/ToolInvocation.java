package com.provenmap.durableagents.tool;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * One call of a tool.
 *
 * @param idempotencyKey derived from the session or workflow instance and the step; the same on every retry
 * @param caller         who is calling, for example {@code agent:customer-service} or {@code workflow:returns}
 * @param subjectId      the customer or other data subject the call concerns, or null
 */
public record ToolInvocation(String toolName, JsonNode arguments, String idempotencyKey, String caller,
                             String subjectId) {}
