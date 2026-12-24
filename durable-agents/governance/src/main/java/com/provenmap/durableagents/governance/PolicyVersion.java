package com.provenmap.durableagents.governance;

import com.provenmap.durableagents.internal.JsonSerializable;

import java.time.Instant;
import java.util.List;

/**
 * One version of the policy and how it came to be.
 *
 * @param revertedTo the version this one restored, or null for an ordinary change
 * @param diff       one line per value that changed
 */
public record PolicyVersion(long version, List<PolicyChange> changes, Long revertedTo, List<String> diff, String by,
                            String reason, Instant at, Policy policy) implements JsonSerializable {

    public PolicyVersion {
        changes = changes == null ? List.of() : List.copyOf(changes);
        diff = diff == null ? List.of() : List.copyOf(diff);
    }
}
