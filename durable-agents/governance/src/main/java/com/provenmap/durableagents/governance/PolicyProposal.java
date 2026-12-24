package com.provenmap.durableagents.governance;

import com.provenmap.durableagents.internal.JsonSerializable;

import java.time.Instant;
import java.util.List;

/**
 * A policy change that waits: for a second person's review, for the time it should apply, or both. Applied, it
 * becomes an ordinary {@link PolicyVersion}.
 *
 * @param baseVersion   the policy version the proposer saw; the diff is against it
 * @param applyAt       when to apply it; null for as soon as it may
 * @param needsReview   true when a second person must approve it first
 * @param diff          one line per value the changes would set, against the base version
 * @param appliedVersion the policy version it became, once applied
 * @param message       why it was not applied, when it was not
 */
public record PolicyProposal(String id, List<PolicyChange> changes, long baseVersion, String by, String reason,
                             Instant proposedAt, Instant applyAt, boolean needsReview, Status status,
                             String reviewedBy, String reviewNote, Instant reviewedAt, Long appliedVersion,
                             String message, List<String> diff) implements JsonSerializable {

    public enum Status {
        /** Waiting for a second person. */
        WAITING_REVIEW,
        /** Approved, or needing no review, and waiting for its time. */
        SCHEDULED,
        APPLIED,
        /** The reviewer said no. */
        REJECTED,
        /** The proposer took it back. */
        WITHDRAWN,
        /** It could not be applied when its time came. */
        FAILED
    }

    public PolicyProposal {
        changes = changes == null ? List.of() : List.copyOf(changes);
        diff = diff == null ? List.of() : List.copyOf(diff);
    }

    public boolean open() {
        return status == Status.WAITING_REVIEW || status == Status.SCHEDULED;
    }

    PolicyProposal with(Status s, String reviewer, String note, Instant at, Long version, String msg) {
        return new PolicyProposal(id, changes, baseVersion, by, reason, proposedAt, applyAt, needsReview, s,
                reviewer != null ? reviewer : reviewedBy, note != null ? note : reviewNote, at != null ? at : reviewedAt,
                version != null ? version : appliedVersion, msg != null ? msg : message, diff);
    }

    /** For the policy entity, which lives in another package. */
    public static PolicyProposal update(PolicyProposal p, Status s, String reviewer, String note, Instant at, Long version,
                                        String msg) {
        return p.with(s, reviewer, note, at, version, msg);
    }
}
