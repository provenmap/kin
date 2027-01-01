package com.provenmap.kin.console.mcp;

import com.provenmap.kin.governance.Principal;

import java.util.Optional;

/**
 * Turns the bearer token of a request into the {@link Principal} it acts as, or refuses it. The application
 * supplies this, for example by checking a JWT and reading roles from its claims. The principal's role grants
 * decide what the caller may do, exactly as they do for a person signed in to the console. The token itself is
 * never logged or stored by this module.
 */
@FunctionalInterface
public interface ConsoleMcpAuthorizer {

    /** {@code bearerToken} is null when the request carries none. */
    Optional<Principal> authorize(String bearerToken);

    /** For local development only: every request, with or without a token, acts as {@code principal}. */
    static ConsoleMcpAuthorizer allowAll(Principal principal) {
        return token -> Optional.of(principal);
    }
}
