package com.provenmap.kin.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.governance.Principal;
import com.provenmap.kin.json.Json;

import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Signs people in with OpenID Connect (authorization code flow). The console sends the browser to the identity
 * provider, takes the code it returns, exchanges it for an ID token at the token endpoint, and checks the token: an
 * RS256 signature from one of the provider's published keys, the issuer, the audience, the expiry and the nonce.
 * The application turns the token's claims into a principal with console roles, for example from a groups claim.
 *
 * <pre>{@code
 * OidcAuth.builder("https://login.example.com", "console")
 *         .clientSecret(System.getenv("CONSOLE_OIDC_SECRET"))
 *         .principal(claims -> claims.path("groups").toString().contains("ops")
 *                 ? Optional.of(new Principal(claims.path("sub").asText(), claims.path("name").asText(),
 *                         List.of(RoleGrant.of(ConsoleRole.OPERATOR))))
 *                 : Optional.empty())
 *         .build();
 * }</pre>
 */
public final class OidcAuth implements ConsoleAuth {

    private final String issuer;
    private final String clientId;
    private final String clientSecret;
    private final String scopes;
    private final String label;
    private final Function<JsonNode, Optional<Principal>> principal;
    private final Function<Principal, CompletionStage<Optional<Principal>>> current;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private volatile JsonNode discovery;
    private final Map<String, PublicKey> keys = new ConcurrentHashMap<>();

    private OidcAuth(Builder b) {
        this.issuer = b.issuer.endsWith("/") ? b.issuer.substring(0, b.issuer.length() - 1) : b.issuer;
        this.clientId = b.clientId;
        this.clientSecret = b.clientSecret;
        this.scopes = b.scopes;
        this.label = b.label;
        this.principal = b.principal;
        this.current = b.current;
    }

    public static Builder builder(String issuer, String clientId) {
        return new Builder(issuer, clientId);
    }

    @Override
    public Kind kind() {
        return Kind.REDIRECT;
    }

    @Override
    public String label() {
        return label;
    }

    @Override
    public String signInUrl(String state, String nonce, String redirectUri) {
        JsonNode d = discovery();
        Map<String, String> q = new LinkedHashMap<>();
        q.put("response_type", "code");
        q.put("client_id", clientId);
        q.put("redirect_uri", redirectUri);
        q.put("scope", scopes);
        q.put("state", state);
        q.put("nonce", nonce);
        return d.path("authorization_endpoint").asText() + "?" + form(q);
    }

    @Override
    public CompletionStage<Optional<Principal>> current(Principal signedIn) {
        return current.apply(signedIn);
    }

    @Override
    public CompletionStage<Optional<Principal>> callback(Map<String, String> params, String nonce, String redirectUri) {
        String code = params.get("code");
        if (code == null) return CompletableFuture.completedFuture(Optional.empty());
        Map<String, String> body = new LinkedHashMap<>();
        body.put("grant_type", "authorization_code");
        body.put("code", code);
        body.put("redirect_uri", redirectUri);
        body.put("client_id", clientId);
        if (clientSecret != null) body.put("client_secret", clientSecret);
        HttpRequest req = HttpRequest.newBuilder(URI.create(discovery().path("token_endpoint").asText()))
                .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.ofString(form(body))).build();
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).thenApply(r -> {
            if (r.statusCode() != 200) throw new IllegalStateException("The token endpoint answered " + r.statusCode());
            String idToken = Json.parse(r.body()).path("id_token").asText(null);
            if (idToken == null) throw new IllegalStateException("The token endpoint returned no ID token");
            return principal.apply(verify(idToken, nonce));
        });
    }

    /** Checks an ID token and returns its claims. */
    JsonNode verify(String jwt, String nonce) {
        String[] parts = jwt.split("\\.");
        if (parts.length != 3) throw new IllegalArgumentException("Not a JWT");
        JsonNode header = Json.parse(new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8));
        if (!"RS256".equals(header.path("alg").asText())) throw new IllegalArgumentException("Only RS256 ID tokens are accepted");
        PublicKey key = key(header.path("kid").asText(""));
        try {
            Signature s = Signature.getInstance("SHA256withRSA");
            s.initVerify(key);
            s.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!s.verify(Base64.getUrlDecoder().decode(parts[2]))) throw new IllegalArgumentException("Bad ID token signature");
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalArgumentException("Bad ID token signature", e);
        }
        JsonNode claims = Json.parse(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
        String iss = claims.path("iss").asText("");
        if (!iss.equals(issuer) && !iss.equals(issuer + "/")) throw new IllegalArgumentException("ID token from another issuer");
        JsonNode aud = claims.path("aud");
        boolean forUs = aud.isArray() ? java.util.stream.StreamSupport.stream(aud.spliterator(), false)
                .anyMatch(a -> clientId.equals(a.asText())) : clientId.equals(aud.asText());
        if (!forUs) throw new IllegalArgumentException("ID token for another client");
        if (Instant.now().getEpochSecond() > claims.path("exp").asLong(0) + 60) throw new IllegalArgumentException("ID token expired");
        if (nonce != null && !nonce.equals(claims.path("nonce").asText())) throw new IllegalArgumentException("ID token nonce does not match");
        return claims;
    }

    private PublicKey key(String kid) {
        PublicKey k = keys.get(kid);
        if (k != null) return k;
        // Unknown key: the provider may have rotated keys, so read them again.
        JsonNode jwks = get(discovery().path("jwks_uri").asText());
        for (JsonNode j : jwks.path("keys")) {
            if (!"RSA".equals(j.path("kty").asText())) continue;
            try {
                BigInteger n = new BigInteger(1, Base64.getUrlDecoder().decode(j.path("n").asText()));
                BigInteger e = new BigInteger(1, Base64.getUrlDecoder().decode(j.path("e").asText()));
                keys.put(j.path("kid").asText(""), KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(n, e)));
            } catch (java.security.GeneralSecurityException ex) {
                throw new IllegalStateException("Bad key in " + issuer + "'s key set", ex);
            }
        }
        k = keys.get(kid);
        if (k == null) throw new IllegalArgumentException("ID token signed with an unknown key");
        return k;
    }

    private JsonNode discovery() {
        JsonNode d = discovery;
        if (d == null) {
            d = get(issuer + "/.well-known/openid-configuration");
            discovery = d;
        }
        return d;
    }

    private JsonNode get(String url) {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
                    .header("Accept", "application/json").build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new IllegalStateException(url + " answered " + r.statusCode());
            return Json.parse(r.body());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Could not read " + url, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String form(Map<String, String> m) {
        return m.entrySet().stream().map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
    }

    public static final class Builder {
        private final String issuer;
        private final String clientId;
        private String clientSecret;
        private String scopes = "openid profile email";
        private String label = "Sign in with your organization";
        private Function<JsonNode, Optional<Principal>> principal;
        private Function<Principal, CompletionStage<Optional<Principal>>> current =
                p -> CompletableFuture.completedFuture(Optional.of(p));

        private Builder(String issuer, String clientId) {
            this.issuer = issuer;
            this.clientId = clientId;
        }

        /** The client secret, for confidential clients. Read it from the environment or a secret store, never code. */
        public Builder clientSecret(String secret) {
            this.clientSecret = secret;
            return this;
        }

        public Builder scopes(String scopes) {
            this.scopes = scopes;
            return this;
        }

        public Builder label(String label) {
            this.label = label;
            return this;
        }

        /** Turns the ID token's claims into a principal; empty refuses the sign-in. Required. */
        public Builder principal(Function<JsonNode, Optional<Principal>> fromClaims) {
            this.principal = fromClaims;
            return this;
        }

        /**
         * Looks up the roles a signed-in person has now, on every request; see {@link ConsoleAuth#current}. Without it
         * the roles from the ID token hold until the session ends, whatever changes at the identity provider.
         */
        public Builder currentRoles(Function<Principal, CompletionStage<Optional<Principal>>> lookup) {
            this.current = lookup;
            return this;
        }

        public OidcAuth build() {
            if (principal == null) throw new IllegalStateException("OidcAuth needs principal(...) to give people console roles");
            return new OidcAuth(this);
        }
    }
}
