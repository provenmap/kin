package com.provenmap.durableagents.governance;

/** One role within one scope. */
public record RoleGrant(ConsoleRole role, Scope scope) {

    public static RoleGrant of(ConsoleRole role) {
        return new RoleGrant(role, Scope.all());
    }

    public static RoleGrant of(ConsoleRole role, Scope scope) {
        return new RoleGrant(role, scope);
    }
}
