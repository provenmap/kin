package com.provenmap.durableagents.viewer;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * What an application lets the dev viewer's scenario panel do in demo mode: change the rate of its simulated
 * traffic, and run scripted moves of its own (for example, a burst of large refunds that need approval).
 * The viewer adds its own moves on top: stop a node, fault a robot, run an agent out of budget, replay a session.
 *
 * <p>Passed to {@link DevViewer#start(com.provenmap.durableagents.DurableAgents, DevViewer.Options, DemoControls)}. Nothing
 * here is used outside demo mode.
 */
public interface DemoControls {

    /** A scripted move: its name, the button's label, and what to watch for once it runs. */
    record Scenario(String name, String label, String caption) {}

    /**
     * One piece of work a person can start from the work map: its name, the button's label, one line on what to
     * watch, and a description of the whole path, shown above the steps once it is started.
     */
    record Start(String name, String label, String caption, String description) {
        public Start(String name, String label, String caption) {
            this(name, label, caption, null);
        }
    }

    /**
     * Work that was started. The map follows it by its entity: {@code workflow} and an instance id, or
     * {@code session} and {@code <agent type>|<session id>}.
     */
    record Started(String note, String entityType, String entityId) {}

    DemoControls NONE = new DemoControls() {};

    /** Work a person can start by hand. Empty hides the work map's start panel. */
    default List<Start> starts() {
        return List.of();
    }

    /** Starts one of {@link #starts()}; completes once it is running, not when it has finished. */
    default CompletionStage<Started> start(String name) {
        return CompletableFuture.failedFuture(new IllegalArgumentException("Nothing to start called " + name));
    }

    /**
     * Whether the work map may approve and reject tasks. Off unless the application turns it on, even in demo mode:
     * the page has no sign-in and checks no role or limit, and a decision is recorded in the name of the person
     * holding the task, with a note that it came from the viewer. For made-up data only; real approvals belong in
     * the console.
     */
    default boolean answersTasks() {
        return false;
    }

    /**
     * An icon for an agent type on the work map: {@code tag}, {@code chat}, {@code pin}, {@code plan} or
     * {@code approve}. Agents not named here get the plain agent icon.
     */
    default java.util.Map<String, String> agentIcons() {
        return java.util.Map.of();
    }

    /**
     * Published workflow ids to draw on the work map before they have run. Workflows that a trigger starts, and
     * those already seen running, are drawn without being named here.
     */
    default List<String> workflows() {
        return List.of();
    }

    /** New work started per minute, or a negative number when the application has no traffic it can change. */
    default double trafficPerMinute() {
        return -1;
    }

    /** Sets the traffic rate, in new work per minute. */
    default void setTrafficPerMinute(double perMinute) {
        throw new UnsupportedOperationException("This application has no traffic the viewer can change");
    }

    /** The application's own scripted moves. */
    default List<Scenario> scenarios() {
        return List.of();
    }

    /** Runs one of {@link #scenarios()} and completes with a short note of what it did. */
    default CompletionStage<String> run(String scenario) {
        return CompletableFuture.failedFuture(new IllegalArgumentException("No scenario " + scenario));
    }

    /** The model a demo replay asks instead of the recorded one, or null to ask the same model again. */
    default String replayModel() {
        return null;
    }
}
