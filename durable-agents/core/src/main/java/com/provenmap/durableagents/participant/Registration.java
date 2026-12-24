package com.provenmap.durableagents.participant;

import com.provenmap.durableagents.internal.JsonSerializable;

import java.util.List;

/**
 * A participant's entry in the directory: what it can do and where it is. No names or contact details:
 * for people those come from the application's {@code PersonDirectory} when a screen needs them.
 *
 * @param location optional, for example a site or a warehouse zone
 * @param active   false once retired; retired participants are never chosen
 */
public record Registration(ParticipantId id, List<Capability> capabilities, String location, boolean active)
        implements JsonSerializable {

    public Registration {
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
    }

    public static Registration of(ParticipantId id, Capability... capabilities) {
        return new Registration(id, List.of(capabilities), null, true);
    }

    public Registration withLocation(String newLocation) {
        return new Registration(id, capabilities, newLocation, active);
    }

    public Registration retired() {
        return new Registration(id, capabilities, location, false);
    }

    public Capability capability(String name) {
        for (Capability c : capabilities) if (c.name().equals(name)) return c;
        return null;
    }

    public boolean can(String name) {
        return capability(name) != null;
    }
}
