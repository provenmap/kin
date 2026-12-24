package com.provenmap.durableagents.agent;

/** A versioned system prompt. A new wording is a new version; recorded steps name the version used. */
public record PromptTemplate(String id, String version, String text) {}
