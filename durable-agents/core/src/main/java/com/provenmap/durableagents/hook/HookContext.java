package com.provenmap.durableagents.hook;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.expr.ExpressionEngine;

/**
 * What a hook knows about the turn it runs in.
 *
 * @param settings    the agent's skill settings for this turn, flat, as approval conditions read them
 * @param expressions the runtime's expression engine, for hooks that evaluate conditions
 */
public record HookContext(String agentType, String sessionId, String turnId, String agentVersion, String subjectId,
                          JsonNode settings, ExpressionEngine expressions) {}
