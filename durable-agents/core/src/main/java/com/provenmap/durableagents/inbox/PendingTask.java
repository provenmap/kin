package com.provenmap.durableagents.inbox;

import com.fasterxml.jackson.databind.JsonNode;

/** An open human task with its details read from the payload store (null if erased). */
public record PendingTask(HumanTask task, JsonNode details) {}
