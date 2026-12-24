package com.provenmap.durableagents.participant;

import com.provenmap.durableagents.internal.JsonSerializable;

import java.time.Instant;

/**
 * Whether a participant can take work now. Kept in Pekko Distributed Data, not in the journal,
 * because it changes often and the participants report it again after a restart.
 */
public record Presence(State state, Instant since, Instant lastSeen) implements JsonSerializable {

    public enum State { AVAILABLE, BUSY, AWAY, OFFLINE }

    public static Presence unknown() {
        return new Presence(State.OFFLINE, null, null);
    }

    public boolean available() {
        return state == State.AVAILABLE;
    }
}
