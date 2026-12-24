package com.provenmap.durableagents.agent;

import java.math.BigDecimal;

/**
 * Token and spend limits. Zero or null means no limit.
 * Per-call and per-session limits are checked in the session; the per-day limit spans sessions and is
 * held by one budget entity per agent type and day.
 */
public record Budget(long maxTokensPerCall, BigDecimal maxSpendPerCall,
                     long maxTokensPerSession, BigDecimal maxSpendPerSession,
                     long maxTokensPerDay, BigDecimal maxSpendPerDay) {

    public static final Budget UNLIMITED = new Budget(0, null, 0, null, 0, null);

    public static Budget unlimited() {
        return UNLIMITED;
    }

    public Budget perCall(long tokens, String spend) {
        return new Budget(tokens, spend == null ? null : new BigDecimal(spend), maxTokensPerSession, maxSpendPerSession,
                maxTokensPerDay, maxSpendPerDay);
    }

    public Budget perSession(long tokens, String spend) {
        return new Budget(maxTokensPerCall, maxSpendPerCall, tokens, spend == null ? null : new BigDecimal(spend),
                maxTokensPerDay, maxSpendPerDay);
    }

    public Budget perDay(long tokens, String spend) {
        return new Budget(maxTokensPerCall, maxSpendPerCall, maxTokensPerSession, maxSpendPerSession, tokens,
                spend == null ? null : new BigDecimal(spend));
    }

    /** True when any limit is set, so each model call's reply size is limited to what the budgets have left. */
    public boolean limitsReplies() {
        return maxTokensPerCall > 0 || maxTokensPerSession > 0 || hasDailyLimit()
                || (maxSpendPerCall != null && maxSpendPerCall.signum() > 0)
                || (maxSpendPerSession != null && maxSpendPerSession.signum() > 0);
    }

    public boolean hasDailyLimit() {
        return maxTokensPerDay > 0 || (maxSpendPerDay != null && maxSpendPerDay.signum() > 0);
    }
}
