package com.provenmap.kin.governance;

import java.math.BigDecimal;

/**
 * Limits a role to part of the system: one agent type, one workflow type, or one task role (such as a capability's
 * inbox), optionally up to an amount. {@link #all()} covers everything.
 *
 * @param maxAmount for approvers: the largest {@code amount} argument they may approve, also after they edit it; null
 *                  for no limit. A task whose amount cannot be read is not covered by a limited scope
 */
public record Scope(Kind kind, String value, BigDecimal maxAmount) {

    public enum Kind { ALL, AGENT, WORKFLOW, ROLE }

    public static Scope all() {
        return new Scope(Kind.ALL, null, null);
    }

    public static Scope agent(String agentType) {
        return new Scope(Kind.AGENT, agentType, null);
    }

    public static Scope workflow(String workflowId) {
        return new Scope(Kind.WORKFLOW, workflowId, null);
    }

    public static Scope role(String role) {
        return new Scope(Kind.ROLE, role, null);
    }

    public Scope upTo(String amount) {
        return new Scope(kind, value, new BigDecimal(amount));
    }

    public boolean covers(Target t) {
        boolean inScope = switch (kind) {
            case ALL -> true;
            case AGENT -> value.equals(t.agentType());
            case WORKFLOW -> value.equals(t.workflowId());
            case ROLE -> value.equals(t.role());
        };
        if (!inScope) return false;
        if (maxAmount == null) return true;
        return !t.amountUnknown() && (t.amount() == null || t.amount().compareTo(maxAmount) <= 0);
    }

    @Override
    public String toString() {
        String s = kind == Kind.ALL ? "everything" : kind.name().toLowerCase(java.util.Locale.ROOT) + " " + value;
        return maxAmount == null ? s : s + " up to " + maxAmount.toPlainString();
    }
}
