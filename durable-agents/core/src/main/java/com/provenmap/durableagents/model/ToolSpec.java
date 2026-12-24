package com.provenmap.durableagents.model;

import com.fasterxml.jackson.databind.JsonNode;

/** A tool as the model sees it: name, description and JSON Schema of its arguments. */
public record ToolSpec(String name, String description, JsonNode inputSchema) {}
