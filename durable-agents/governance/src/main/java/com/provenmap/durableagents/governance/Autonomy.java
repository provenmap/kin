package com.provenmap.durableagents.governance;

/**
 * How much an agent type may do without a person. Set per agent type in the {@link Policy}; it decides the approval
 * rule of every tool call that changes something. Read-only tools are never asked about.
 */
public enum Autonomy {
    /** The agent only proposes: every call that changes something is shown to a person, who carries it out. */
    SUGGEST,
    /** Every call that changes something waits for a person's approval. */
    APPROVE,
    /** The rules the agent declares apply: approval above limits. The default. */
    LIMITED,
    /** No approvals, except for tools switched to ask. Guardrails and hooks still apply. */
    FULL
}
