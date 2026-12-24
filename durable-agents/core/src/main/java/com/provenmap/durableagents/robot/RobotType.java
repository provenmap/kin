package com.provenmap.durableagents.robot;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Optional;

/**
 * What the application tells the library about one kind of robot. {@code S} is the robot's current state as the
 * application models it (position, battery, load); {@code R} is one report from the fleet. Both are converted to
 * and from JSON with the classes given here, so the library's own messages stay concrete classes.
 */
public interface RobotType<S, R> {

    String name();

    Class<S> stateClass();

    Class<R> reportClass();

    S initialState();

    /** The state after a report. Called for every report; never journaled. */
    S apply(S state, R report);

    /** The task update a report carries, if any. Only these change what the journal records. */
    Optional<TaskUpdate> taskUpdate(R report);

    /** Whether the robot, in this state, can take a task with this capability and input. */
    default boolean canTake(S state, String capability, JsonNode input) {
        return true;
    }
}
