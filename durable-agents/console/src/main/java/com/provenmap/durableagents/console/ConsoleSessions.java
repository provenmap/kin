package com.provenmap.durableagents.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.governance.ConsoleRole;
import com.provenmap.durableagents.governance.Principal;
import com.provenmap.durableagents.governance.RoleGrant;
import com.provenmap.durableagents.governance.Scope;
import com.provenmap.durableagents.json.Json;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * Console sessions as signed cookies: the cookie holds who the person is and when the session ends, signed with
 * HMAC-SHA256, so any console node with the same key can read it and no session table is needed. The CSRF token is
 * derived from the session id; every request that changes something must send it in {@code X-CSRF-Token}.
 *
 * <p>Signing out clears the cookie in that browser. A copied cookie stays valid until it expires, so keep
 * {@code sessionLength} short.
 */
final class ConsoleSessions {

    static final String COOKIE = "da_console";
    static final String FLOW_COOKIE = "da_console_flow";

    record Session(String sid, Principal principal, Instant expires) {}

    private final byte[] key;
    private final Duration length;
    private final SecureRandom random = new SecureRandom();

    ConsoleSessions(byte[] key, Duration length) {
        if (key == null || key.length < 32) throw new IllegalArgumentException("The console's signing key needs at least 32 bytes");
        this.key = key.clone();
        this.length = length;
    }

    static byte[] randomKey() {
        byte[] k = new byte[32];
        new SecureRandom().nextBytes(k);
        return k;
    }

    Duration length() {
        return length;
    }

    String newId() {
        byte[] b = new byte[18];
        random.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** A new session's cookie value. */
    String issue(Principal p) {
        ObjectNode o = Json.object().put("sid", newId()).put("id", p.id()).put("name", p.name())
                .put("exp", Instant.now().plus(length).getEpochSecond());
        ArrayNode grants = o.putArray("grants");
        for (RoleGrant g : p.grants()) {
            ObjectNode gn = grants.addObject().put("role", g.role().name()).put("scope", g.scope().kind().name());
            if (g.scope().value() != null) gn.put("value", g.scope().value());
            if (g.scope().maxAmount() != null) gn.put("max", g.scope().maxAmount().toPlainString());
        }
        return sign(Json.write(o));
    }

    /** The session a cookie value holds, when its signature is good and it has not expired. */
    Optional<Session> read(String cookie) {
        Optional<String> body = verify(cookie);
        if (body.isEmpty()) return Optional.empty();
        try {
            JsonNode o = Json.parse(body.get());
            Instant exp = Instant.ofEpochSecond(o.path("exp").asLong());
            if (Instant.now().isAfter(exp)) return Optional.empty();
            List<RoleGrant> grants = new ArrayList<>();
            for (JsonNode g : o.path("grants")) {
                Scope.Kind kind = Scope.Kind.valueOf(g.path("scope").asText("ALL"));
                BigDecimal max = g.hasNonNull("max") ? new BigDecimal(g.path("max").asText()) : null;
                grants.add(RoleGrant.of(ConsoleRole.valueOf(g.path("role").asText()),
                        new Scope(kind, g.path("value").asText(null), max)));
            }
            return Optional.of(new Session(o.path("sid").asText(),
                    new Principal(o.path("id").asText(), o.path("name").asText(), grants), exp));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** The CSRF token of a session. */
    String csrf(String sid) {
        return b64(hmac("csrf:" + sid));
    }

    boolean csrfMatches(String sid, String token) {
        return token != null && MessageDigest.isEqual(csrf(sid).getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
    }

    /** A signed value: {@code base64url(body).base64url(hmac)}. */
    String sign(String body) {
        String b = b64(body.getBytes(StandardCharsets.UTF_8));
        return b + "." + b64(hmac(b));
    }

    Optional<String> verify(String signed) {
        if (signed == null) return Optional.empty();
        int dot = signed.lastIndexOf('.');
        if (dot <= 0) return Optional.empty();
        String b = signed.substring(0, dot);
        String mac = signed.substring(dot + 1);
        if (!MessageDigest.isEqual(b64(hmac(b)).getBytes(StandardCharsets.UTF_8), mac.getBytes(StandardCharsets.UTF_8))) {
            return Optional.empty();
        }
        try {
            return Optional.of(new String(Base64.getUrlDecoder().decode(b), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private byte[] hmac(String s) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(s.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }
}
