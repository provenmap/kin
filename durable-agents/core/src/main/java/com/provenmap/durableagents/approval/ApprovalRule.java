package com.provenmap.durableagents.approval;

import java.time.Duration;

/**
 * How one tool call is approved.
 *
 * @param condition  for {@link ApprovalMode#ASK_ABOVE_LIMIT}: an expression evaluated against
 *                   {@code {"args": <call arguments>, "limits": <policy limits for the agent>}}; true means ask
 * @param role       the role that decides
 * @param timeout    how long to wait for a decision; null waits indefinitely
 * @param escalateTo the role asked when the first one does not decide in time; null rejects on timeout
 */
public record ApprovalRule(ApprovalMode mode, String condition, String role, Duration timeout, String escalateTo) {

    public static ApprovalRule never() {
        return new ApprovalRule(ApprovalMode.NEVER_ASK, null, null, null, null);
    }

    public static ApprovalRule always(String role) {
        return new ApprovalRule(ApprovalMode.ALWAYS_ASK, null, role, null, null);
    }

    public static ApprovalRule above(String condition, String role) {
        return new ApprovalRule(ApprovalMode.ASK_ABOVE_LIMIT, condition, role, null, null);
    }

    public static ApprovalRule proposeOnly(String role) {
        return new ApprovalRule(ApprovalMode.PROPOSE_ONLY, null, role, null, null);
    }

    public ApprovalRule withTimeout(Duration t, String escalateToRole) {
        return new ApprovalRule(mode, condition, role, t, escalateToRole);
    }

    public ApprovalRule withMode(ApprovalMode m) {
        return new ApprovalRule(m, condition, role, timeout, escalateTo);
    }
}
