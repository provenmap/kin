package com.provenmap.durableagents.robot;

import com.provenmap.durableagents.participant.Capability;

import java.util.List;

/** A robot a fleet connector knows about. Registered in the directory at startup. */
public record RobotInfo(String id, List<Capability> capabilities, String location) {

    public RobotInfo {
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
    }
}
