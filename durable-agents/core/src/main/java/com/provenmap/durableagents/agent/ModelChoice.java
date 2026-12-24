package com.provenmap.durableagents.agent;

/** The model an agent uses, and the one it falls back to when the first keeps failing. */
public record ModelChoice(String primary, String fallback) {}
