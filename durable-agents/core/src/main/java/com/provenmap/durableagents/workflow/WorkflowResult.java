package com.provenmap.durableagents.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.internal.JsonSerializable;

/** A finished workflow instance: its status and, when completed, the result of its end node. */
public record WorkflowResult(String instanceId, String workflowId, int version, WorkflowStatus.Status status,
                             JsonNode result, String failureKind, String failure) implements JsonSerializable {}
