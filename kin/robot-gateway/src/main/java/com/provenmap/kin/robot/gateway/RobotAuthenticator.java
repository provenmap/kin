package com.provenmap.kin.robot.gateway;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/**
 * Decides whether a connecting robot is who it says it is. Called once for each {@code Hello}, on a gRPC thread,
 * so it must answer quickly. The token is what the robot sent in the {@code authorization} metadata after
 * {@code Bearer }, or null if it sent none.
 */
@FunctionalInterface
public interface RobotAuthenticator {

    boolean allows(String robotId, String fleet, String token);

    /** One token per robot id. A robot with no entry is refused. Tokens are compared in constant time. */
    static RobotAuthenticator tokens(Map<String, String> tokenByRobotId) {
        Map<String, String> tokens = Map.copyOf(tokenByRobotId);
        return (robotId, fleet, token) -> {
            String expected = tokens.get(robotId);
            if (expected == null || token == null) return false;
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
        };
    }

    /** Accepts every robot with any token or none. For tests and a first run on one machine only. */
    static RobotAuthenticator insecureAllowAll() {
        return (robotId, fleet, token) -> true;
    }
}
