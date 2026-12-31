package com.provenmap.kin.robot;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * The link to a fleet manager or to the robots themselves: sends commands and delivers reports. Implementations
 * adapt a vendor API, MQTT, ROS bridges or a simulator. Reports may arrive more than once; the robot entity ignores
 * task updates it has already recorded.
 */
public interface FleetConnector<R> {

    /** The robots this connector reaches, registered as participants at startup. */
    List<RobotInfo> robots();

    /** Sends a command. The stage fails if the robot could not be reached. */
    CompletionStage<Void> send(RobotCommand command);

    /** Called once at startup with where reports and connection changes go. */
    void subscribe(Listener<R> listener);

    /**
     * How long an online robot of this connector may send nothing before it counts as offline. Null uses
     * {@code kin.robot-silence-limit}. A connector whose robots send heartbeats returns a few heartbeat intervals.
     */
    default Duration silenceLimit() {
        return null;
    }

    interface Listener<R> {
        void onReport(String robotId, R report);

        void onConnection(String robotId, boolean online);

        /**
         * The robot connected and said what it holds, so the entity can merge: a sent task the robot no longer
         * holds is sent again with the same idempotency key, and a task the robot holds that the runtime has
         * closed is cancelled on the robot. Use it in place of {@code onConnection(robotId, true)} when the robot
         * can list its tasks.
         *
         * @param heldTaskIds the tasks the robot is working on or has an unacknowledged final update for
         * @param paused      whether the robot is holding its work after a {@code PAUSE}
         */
        void onConnected(String robotId, List<String> heldTaskIds, boolean paused);

        /**
         * A task update that arrives as its own message, not inside a report. The stage completes once the robot's
         * entity has recorded the update, or has nothing to record (progress, a repeat, a task the robot does not
         * hold). A connector that acknowledges updates to the robot does so only then.
         */
        CompletionStage<Void> onTaskUpdate(String robotId, TaskUpdate update);

        /** The robot is still there but has nothing to report. */
        void onHeartbeat(String robotId);
    }
}
