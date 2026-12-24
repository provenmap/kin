package com.provenmap.durableagents.console;

import com.provenmap.durableagents.DurableAgents;

import java.time.Instant;

/**
 * Sends new approvals and alerts to the application's own channels: chat, email, paging. The library sends nothing
 * itself; without a notifier the console only shows them. Notices carry ids, titles and links, never payloads, so a
 * notifier cannot leak a customer's data into a channel by accident.
 *
 * <p>Methods are called on the console's own threads and must not block for long. Each console node calls them for
 * what it sees; run the console on one node, or deduplicate by {@code id}, if every node serves it.
 */
public interface Notifier {

    Notifier NONE = new Notifier() {};

    /** What the notifier may use. */
    record Context(DurableAgents runtime) {}

    /**
     * Something a person needs to act on.
     *
     * @param kind   approval, workflow-failed, budget, agent-paused or review
     * @param id     a stable id, for deduplicating
     * @param title  one line, without customer data
     * @param role   the role whose inbox it is in, when it is a task
     * @param link   the console path that opens it, for example {@code #/approvals/<id>}
     */
    record Notice(String kind, String id, String title, String role, String link, Instant at) {}

    /** Called once when the console starts. */
    default void start(Context context) {}

    /** A new approval or task is waiting. */
    default void approvalWaiting(Notice notice) {}

    /** An alert: a failed workflow instance, an agent over 80% of its daily budget, a paused agent. */
    default void alert(Notice notice) {}

    /** A policy change is waiting for a second person's review. */
    default void reviewRequested(Notice notice) {}
}
