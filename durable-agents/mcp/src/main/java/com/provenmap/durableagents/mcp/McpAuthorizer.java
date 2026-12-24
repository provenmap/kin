package com.provenmap.durableagents.mcp;

import java.util.Optional;

/**
 * Turns the bearer token of a request into a principal, or refuses it. The application supplies this, for example
 * by checking a JWT; the token itself is never logged or stored by this module.
 */
@FunctionalInterface
public interface McpAuthorizer {

    Optional<McpPrincipal> authorize(String bearerToken);

    /** For local development only: everyone is "anonymous" with the given scopes. */
    static McpAuthorizer allowAll(java.util.Set<String> scopes) {
        McpPrincipal p = new McpPrincipal("anonymous", scopes);
        return token -> Optional.of(p);
    }
}
