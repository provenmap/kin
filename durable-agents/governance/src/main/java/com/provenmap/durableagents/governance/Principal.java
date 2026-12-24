package com.provenmap.durableagents.governance;

import java.util.List;

/**
 * A signed-in person (or a script with its own credentials). The id goes into {@code by} on every command and
 * into the audit log.
 */
public record Principal(String id, String name, List<RoleGrant> grants) {

    public Principal {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("A principal needs an id");
        grants = grants == null ? List.of() : List.copyOf(grants);
        name = name == null ? id : name;
    }

    public static Principal of(String id, RoleGrant... grants) {
        return new Principal(id, id, List.of(grants));
    }

    /** True when one of the principal's grants has a role that includes the action's and covers the target. */
    public boolean may(ControlAction action, Target target) {
        for (RoleGrant g : grants) {
            if (g.role().includes(action.role()) && g.scope().covers(target)) return true;
        }
        return false;
    }

    public boolean has(ConsoleRole role) {
        return grants.stream().anyMatch(g -> g.role().includes(role));
    }
}
