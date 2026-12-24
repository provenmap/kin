package com.provenmap.durableagents.robot;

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

    interface Listener<R> {
        void onReport(String robotId, R report);

        void onConnection(String robotId, boolean online);
    }
}
