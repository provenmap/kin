package com.provenmap.durableagents.governance;

/** What a person may do in the console and through {@link Governance}. Every role can see what it is scoped to. */
public enum ConsoleRole {
    /** Sees everything in scope; changes nothing. */
    VIEWER,
    /** Decides tasks and approvals for their roles; accepts, declines and delegates. */
    APPROVER,
    /** Pauses and resumes agents and sessions; cancels, retries and skips; reassigns tasks; pauses robots and triggers. */
    OPERATOR,
    /** Changes autonomy, limits, budgets, switches, skill settings and rollouts; publishes workflow specs. */
    POLICY_ADMIN,
    /** Everything, including erasing a data subject and managing who has which role. */
    ADMIN;

    public boolean includes(ConsoleRole other) {
        return this == other || this == ADMIN || other == VIEWER;
    }
}
