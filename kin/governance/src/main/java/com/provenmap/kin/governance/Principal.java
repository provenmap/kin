package com.provenmap.kin.governance;

import java.util.List;

/**
 * A signed-in person (or a script with its own credentials). The id goes into {@code by} on every command and
 * into the audit log.
 *
 * @param via how the principal reached {@link Governance} when it was not the console or the application's own
 *            code, for example {@code mcp}; null otherwise. Recorded on each audit entry.
 */
public record Principal(String id, String name, List<RoleGrant> grants, String via) {

    public Principal {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("A principal needs an id");
        grants = grants == null ? List.of() : List.copyOf(grants);
        name = name == null ? id : name;
    }

    public Principal(String id, String name, List<RoleGrant> grants) {
        this(id, name, grants, null);
    }

    public static Principal of(String id, RoleGrant... grants) {
        return new Principal(id, id, List.of(grants));
    }

    /** The same principal, with how it reached {@link Governance}. */
    public Principal via(String via) {
        return new Principal(id, name, grants, via);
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
