package com.provenmap.durableagents.agent;

/**
 * How much session history the agent keeps.
 *
 * @param maxMessages    the most history items sent to the model; 0 sends all
 * @param summariseAfter when history grows past this many items, older items are summarised by the model
 *                       at the start of the next turn; 0 never summarises
 * @param keepAfterSummary how many recent items stay verbatim after a summary
 */
public record MemoryPolicy(int maxMessages, int summariseAfter, int keepAfterSummary) {
    public static final MemoryPolicy KEEP_ALL = new MemoryPolicy(0, 0, 0);

    public static MemoryPolicy summariseAfter(int items, int keep) {
        return new MemoryPolicy(0, items, keep);
    }
}
