package com.provenmap.kin.governance;

import java.time.Instant;

/**
 * What to look for in the audit log. Null fields match everything. {@code text} matches the reason, target and
 * detail, ignoring case. The range covers at most 92 days; newest entries come first.
 *
 * @param limit the most entries to return, {@link #DEFAULT_LIMIT} when zero or less. {@link Governance#audit} asks the
 *              log for {@link Integer#MAX_VALUE} when the reader has a scope, and applies the limit after the scope
 */
public record AuditQuery(Instant from, Instant to, String by, String action, String targetKind, String target,
                         String text, int limit) {

    public static final int DEFAULT_LIMIT = 200;

    public static AuditQuery lastDays(int days) {
        Instant now = Instant.now();
        return new AuditQuery(now.minus(java.time.Duration.ofDays(days)), now, null, null, null, null, null, DEFAULT_LIMIT);
    }

    public AuditQuery by(String who) {
        return new AuditQuery(from, to, who, action, targetKind, target, text, limit);
    }

    public AuditQuery action(String a) {
        return new AuditQuery(from, to, by, a, targetKind, target, text, limit);
    }

    public AuditQuery target(String kind, String id) {
        return new AuditQuery(from, to, by, action, kind, id, text, limit);
    }

    public AuditQuery text(String t) {
        return new AuditQuery(from, to, by, action, targetKind, target, t, limit);
    }

    public AuditQuery limit(int most) {
        return new AuditQuery(from, to, by, action, targetKind, target, text, most);
    }

    public boolean matches(AuditEntry e) {
        if (from != null && e.at().isBefore(from)) return false;
        if (to != null && e.at().isAfter(to)) return false;
        if (by != null && !by.equals(e.by())) return false;
        if (action != null && !action.equals(e.action())) return false;
        if (targetKind != null && !targetKind.equals(e.targetKind())) return false;
        if (target != null && !target.equals(e.target())) return false;
        if (text != null && !text.isBlank()) {
            String t = text.toLowerCase(java.util.Locale.ROOT);
            String hay = (e.reason() + " " + e.target() + " " + e.detail()).toLowerCase(java.util.Locale.ROOT);
            return hay.contains(t);
        }
        return true;
    }
}
