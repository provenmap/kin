package com.provenmap.kin.workflow;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Work sent to an outside system, such as a robot fleet. The system reports back with
 * {@link com.provenmap.kin.Workflows#completeExternalTask} or {@link com.provenmap.kin.Workflows#failExternalTask}.
 * After a crash the same task id is sent again, so handlers must ignore a task id they already have.
 */
public record ExternalTask(String taskId, String system, String workflowId, String instanceId, String nodeId,
                           JsonNode payload) {}
