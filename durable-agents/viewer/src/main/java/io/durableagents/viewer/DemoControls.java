package io.durableagents.viewer;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * What an application lets the dev viewer's scenario panel do in demo mode: change the rate of its simulated
 * traffic, and run scripted moves of its own (for example, a burst of large refunds that need approval).
 * The viewer adds its own moves on top: stop a node, fault a robot, run an agent out of budget, replay a session.
 *
 * <p>Passed to {@link DevViewer#start(io.durableagents.DurableAgents, DevViewer.Options, DemoControls)}. Nothing
 * here is used outside demo mode.
 */
public interface DemoControls {

    /** A scripted move: its name, the button's label, and what to watch for once it runs. */
    record Scenario(String name, String label, String caption) {}

    DemoControls NONE = new DemoControls() {};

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
