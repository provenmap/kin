package com.provenmap.durableagents.model;

import com.fasterxml.jackson.databind.JsonNode;

/** A tool call the model asks for. {@code id} is the model's own id for the call. */
public record ToolCallRequest(String id, String name, JsonNode arguments) {}
