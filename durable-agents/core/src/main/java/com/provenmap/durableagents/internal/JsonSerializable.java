package com.provenmap.durableagents.internal;

/**
 * Marker for every message, event and state the library persists or sends between nodes.
 * Bound to Pekko's Jackson JSON serializer in reference.conf, so the journal stays readable.
 */
public interface JsonSerializable {}
