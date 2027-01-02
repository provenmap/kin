package com.provenmap.kin.console;

import com.provenmap.kin.governance.Principal;
import com.provenmap.kin.governance.RoleGrant;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/**
 * How people sign in to the console, and who they are once signed in. The principal's id is what goes into
 * {@code by} on every control and into the audit log.
 *
 * <p>Three kinds ship with the library:
 * <ul>
 *   <li>{@link #devUsers}: names and passwords in code, for development only</li>
 *   <li>{@link OidcAuth}: OpenID Connect, signing in at the organization's identity provider</li>
 *   <li>{@link #trustedHeader}: a proxy in front of the console has already signed the person in and passes who
 *       they are in a header</li>
 * </ul>
 * An application with its own sign-in implements this interface.
 */
public interface ConsoleAuth {

    /** What the sign-in page shows: a name-and-password form, a button that goes to the identity provider, or nothing. */
    enum Kind { PASSWORD, REDIRECT, TRUSTED }

    Kind kind();

    /** A short label for the sign-in page, for example "Sign in with Okta". */
    default String label() {
        return switch (kind()) {
            case PASSWORD -> "Sign in";
            case REDIRECT -> "Sign in with your organization";
            case TRUSTED -> "Signed in by the proxy";
        };
    }

    /** {@link Kind#PASSWORD}: checks a name and password. Empty when they do not match. */
    default CompletionStage<Optional<Principal>> signIn(String user, String password) {
        return CompletableFuture.completedFuture(Optional.empty());
    }

    /** {@link Kind#REDIRECT}: where to send the browser to sign in. */
    default String signInUrl(String state, String nonce, String redirectUri) {
        throw new UnsupportedOperationException(kind() + " sign-in has no redirect");
    }

    /** {@link Kind#REDIRECT}: the identity provider sent the browser back with these query parameters. */
    default CompletionStage<Optional<Principal>> callback(Map<String, String> params, String nonce, String redirectUri) {
        return CompletableFuture.completedFuture(Optional.empty());
    }

    /** {@link Kind#TRUSTED}: the principal a request carries, read from its headers (lower-case names). */
    default Optional<Principal> fromHeaders(Map<String, String> headers) {
        return Optional.empty();
    }

    /**
     * The roles a signed-in person has now. Asked on every request of a session, so a role that is taken away stops
     * working at once; empty ends the session. Answer quickly, from memory or a cache. The default keeps the roles the
     * person signed in with until the session ends. Not asked for {@link Kind#TRUSTED}, which reads them each time.
     *
     * @param signedIn the person as they signed in
     */
    default CompletionStage<Optional<Principal>> current(Principal signedIn) {
        return CompletableFuture.completedFuture(Optional.of(signedIn));
    }

    // ------------------------------------------------------------------------------------------- built in

    /** One development user: a name, a password, and their roles. */
    record DevUser(String id, String name, String password, List<RoleGrant> grants) {
        public static DevUser of(String id, String password, RoleGrant... grants) {
            return new DevUser(id, id, password, List.of(grants));
        }

        public DevUser named(String displayName) {
            return new DevUser(id, displayName, password, grants);
        }

        Principal principal() {
            return new Principal(id, name, grants);
        }
    }

    /**
     * Users and passwords held in code. For development and demos only: passwords are compared as given, and the
     * console logs a warning at start when this is in use.
     */
    static ConsoleAuth devUsers(DevUser... users) {
        Map<String, DevUser> byId = new LinkedHashMap<>();
        for (DevUser u : users) byId.put(u.id(), u);
        return new DevUsers(byId);
    }

    /**
     * Trusts a header set by a proxy that has already signed the person in, for example {@code x-forwarded-user}.
     * Only use this when nothing can reach the console except through that proxy.
     *
     * @param header lower-case header name
     * @param lookup turns the header's value into a principal, or empty when that person has no console role
     */
    static ConsoleAuth trustedHeader(String header, Function<String, Optional<Principal>> lookup) {
        String h = header.toLowerCase(java.util.Locale.ROOT);
        return new ConsoleAuth() {
            @Override
            public Kind kind() {
                return Kind.TRUSTED;
            }

            @Override
            public Optional<Principal> fromHeaders(Map<String, String> headers) {
                String v = headers.get(h);
                return v == null || v.isBlank() ? Optional.empty() : lookup.apply(v.trim());
            }
        };
    }

    /** The development users. */
    final class DevUsers implements ConsoleAuth {
        private final Map<String, DevUser> users;

        DevUsers(Map<String, DevUser> users) {
            this.users = Map.copyOf(users);
        }

        @Override
        public Kind kind() {
            return Kind.PASSWORD;
        }

        @Override
        public CompletionStage<Optional<Principal>> signIn(String user, String password) {
            DevUser u = user == null ? null : users.get(user.trim());
            boolean ok = u != null && password != null && MessageDigest.isEqual(
                    u.password().getBytes(StandardCharsets.UTF_8), password.getBytes(StandardCharsets.UTF_8));
            return CompletableFuture.completedFuture(ok ? Optional.of(u.principal()) : Optional.empty());
        }

        @Override
        public CompletionStage<Optional<Principal>> current(Principal signedIn) {
            return CompletableFuture.completedFuture(Optional.ofNullable(users.get(signedIn.id())).map(DevUser::principal));
        }

        /** The user ids, for the sign-in page's hint in development. */
        public List<String> ids() {
            return new ArrayList<>(users.keySet());
        }
    }
}
