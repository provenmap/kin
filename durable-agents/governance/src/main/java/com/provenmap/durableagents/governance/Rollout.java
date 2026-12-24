package com.provenmap.durableagents.governance;

import com.provenmap.durableagents.internal.JsonSerializable;

/**
 * Sends a share of sessions to a new agent version. A session's share is fixed by a hash of its id, so a session
 * keeps its version from turn to turn while the share stays the same.
 *
 * @param percent 0 to 100
 */
public record Rollout(String version, int percent) implements JsonSerializable {

    public Rollout {
        if (version == null || version.isBlank()) throw new IllegalArgumentException("A rollout needs a version");
        if (percent < 0 || percent > 100) throw new IllegalArgumentException("A rollout share is 0 to 100, not " + percent);
    }

    /** True when the session falls in the share. */
    public boolean covers(String sessionId) {
        return Math.floorMod(sessionId.hashCode() * 31 + 7, 100) < percent;
    }
}
