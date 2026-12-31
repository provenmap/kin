package com.provenmap.kin.robot.gateway.internal;

import com.provenmap.kin.internal.JsonSerializable;
import com.provenmap.kin.robot.RobotCommand;
import org.apache.pekko.actor.typed.ActorRef;

/** Messages between gateway nodes: a command for a robot whose stream another node holds. */
public final class Routing {

    private Routing() {}

    /** Published to every gateway node. Only the node that holds the robot's stream answers. */
    public record Routed(RobotCommand command, ActorRef<Delivered> replyTo) implements JsonSerializable {}

    /** The robot acknowledged the command. */
    public record Delivered(String idempotencyKey) implements JsonSerializable {}
}
