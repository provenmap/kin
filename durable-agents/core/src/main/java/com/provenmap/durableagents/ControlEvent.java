package com.provenmap.durableagents;

import java.time.Instant;

/**
 * Something an operator should know about: a budget ran out, an agent type was paused.
 *
 * @param source for example {@code agent:customer-service/session-7}
 */
public record ControlEvent(String source, String kind, String message, Instant at) {}
