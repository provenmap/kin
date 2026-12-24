package com.provenmap.durableagents.mcp;

import java.util.Set;

/** Who is calling the MCP endpoint, and the tool scopes they hold. */
public record McpPrincipal(String name, Set<String> scopes) {

    public McpPrincipal {
        scopes = scopes == null ? Set.of() : Set.copyOf(scopes);
    }

    /** A tool without a scope is open to every authenticated caller. */
    public boolean mayCall(String scope) {
        return scope == null || scope.isBlank() || scopes.contains(scope);
    }
}
