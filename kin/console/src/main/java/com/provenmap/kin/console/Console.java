package com.provenmap.kin.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.kin.Kin;
import com.provenmap.kin.governance.NotAllowedException;
import com.provenmap.kin.governance.Principal;
import com.provenmap.kin.json.Json;
import org.apache.pekko.NotUsed;
import org.apache.pekko.http.javadsl.Http;
import org.apache.pekko.http.javadsl.ServerBinding;
import org.apache.pekko.http.javadsl.model.ContentType;
import org.apache.pekko.http.javadsl.model.ContentTypes;
import org.apache.pekko.http.javadsl.model.HttpEntities;
import org.apache.pekko.http.javadsl.model.HttpHeader;
import org.apache.pekko.http.javadsl.model.HttpMethods;
import org.apache.pekko.http.javadsl.model.HttpRequest;
import org.apache.pekko.http.javadsl.model.HttpResponse;
import org.apache.pekko.http.javadsl.model.MediaTypes;
import org.apache.pekko.http.javadsl.model.StatusCode;
import org.apache.pekko.http.javadsl.model.StatusCodes;
import org.apache.pekko.http.javadsl.model.headers.HttpCookie;
import org.apache.pekko.http.javadsl.model.headers.Location;
import org.apache.pekko.http.javadsl.model.headers.RawHeader;
import org.apache.pekko.http.javadsl.model.headers.SameSite;
import org.apache.pekko.http.javadsl.model.headers.SetCookie;
import org.apache.pekko.http.javadsl.model.sse.ServerSentEvent;
import org.apache.pekko.http.javadsl.server.AllDirectives;
import org.apache.pekko.http.javadsl.server.PathMatchers;
import org.apache.pekko.http.javadsl.server.Route;
import org.apache.pekko.http.javadsl.unmarshalling.Unmarshaller;
import org.apache.pekko.japi.Pair;
import org.apache.pekko.stream.OverflowStrategy;
import org.apache.pekko.stream.javadsl.BroadcastHub;
import org.apache.pekko.stream.javadsl.Keep;
import org.apache.pekko.stream.javadsl.Source;
import org.apache.pekko.stream.javadsl.SourceQueueWithComplete;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

import static org.apache.pekko.http.javadsl.marshalling.sse.EventStreamMarshalling.toEventStream;

/**
 * The governance console: approvals, controls, policies and the audit log, for the people who run an application.
 * A JSON API under {@code /api/v1} and the page that uses it. Every action goes through
 * {@link com.provenmap.kin.governance.Governance}, so it is checked against the signed-in person's roles and
 * written to the audit log.
 *
 * <pre>{@code
 * Console.builder(runtime, ConsoleAuth.devUsers(DevUser.of("ana", "dev", RoleGrant.of(ConsoleRole.ADMIN))))
 *         .options(Console.Options.local(8092))
 *         .start();
 * }</pre>
 */
public final class Console extends AllDirectives {

    private static final Logger log = LoggerFactory.getLogger(Console.class);

    /**
     * @param host           address to bind
     * @param port           port to bind; 0 picks a free one
     * @param title          shown in the page header
     * @param secureCookies  mark cookies Secure; turn on whenever the console is served over HTTPS
     * @param signingKey     at least 32 bytes, the same on every node serving the console; null makes a random key,
     *                       so sessions end when the node restarts and do not carry across nodes
     * @param sessionLength  how long a sign-in lasts
     * @param publicUrl      the console's address as browsers see it, for the sign-in redirect; null uses the request's
     * @param showPayloads   show tool arguments, results and task details; on by default, since deciding needs them
     */
    public record Options(String host, int port, String title, boolean secureCookies, byte[] signingKey,
                          Duration sessionLength, String publicUrl, boolean showPayloads, String viewerUrl,
                          boolean secondReview) {
        public static Options local(int port) {
            return new Options("127.0.0.1", port, "Kin console", false, null, Duration.ofHours(8), null, true, null, true);
        }

        public Options withTitle(String t) {
            return new Options(host, port, t, secureCookies, signingKey, sessionLength, publicUrl, showPayloads, viewerUrl, secondReview);
        }

        public Options withHost(String h) {
            return new Options(h, port, title, secureCookies, signingKey, sessionLength, publicUrl, showPayloads, viewerUrl, secondReview);
        }

        public Options withSecureCookies(boolean on) {
            return new Options(host, port, title, on, signingKey, sessionLength, publicUrl, showPayloads, viewerUrl, secondReview);
        }

        public Options withSigningKey(byte[] key) {
            return new Options(host, port, title, secureCookies, key, sessionLength, publicUrl, showPayloads, viewerUrl, secondReview);
        }

        public Options withSessionLength(Duration d) {
            return new Options(host, port, title, secureCookies, signingKey, d, publicUrl, showPayloads, viewerUrl, secondReview);
        }

        public Options withPublicUrl(String url) {
            return new Options(host, port, title, secureCookies, signingKey, sessionLength, url, showPayloads, viewerUrl, secondReview);
        }

        /** Where the dev viewer runs, such as {@code http://127.0.0.1:8090/}; recent turns then link to it. */
        public Options withViewerUrl(String url) {
            return new Options(host, port, title, secureCookies, signingKey, sessionLength, publicUrl, showPayloads,
                    url == null ? null : url.endsWith("/") ? url : url + "/", secondReview);
        }

        /**
         * Whether a policy change that gives agents more room (higher autonomy, a higher limit or budget, a tool
         * switched back on) needs a second person's review before it applies. On by default. Application code that
         * calls {@code Governance} directly is not held to this.
         */
        public Options withSecondReview(boolean on) {
            return new Options(host, port, title, secureCookies, signingKey, sessionLength, publicUrl, showPayloads, viewerUrl, on);
        }

        public Options withPayloads(boolean on) {
            return new Options(host, port, title, secureCookies, signingKey, sessionLength, publicUrl, on, viewerUrl, secondReview);
        }
    }

    public static Builder builder(Kin runtime, ConsoleAuth auth) {
        return new Builder(runtime, auth);
    }

    public static final class Builder {
        private final Kin runtime;
        private final ConsoleAuth auth;
        private Options options = Options.local(8092);
        private Notifier notifier = Notifier.NONE;
        private int maxInstances = 5000;

        private Builder(Kin runtime, ConsoleAuth auth) {
            // The console is built on the governance module; fail here, with what to do, if it is missing.
            com.provenmap.kin.governance.Governance.of(runtime);
            this.runtime = runtime;
            this.auth = auth;
        }

        public Builder options(Options o) {
            this.options = o;
            return this;
        }

        /** Sends new approvals and alerts to the application's own channels. The library sends nothing itself. */
        public Builder notifier(Notifier n) {
            this.notifier = n == null ? Notifier.NONE : n;
            return this;
        }

        /** How many workflow instances to read from the journal at start for the lists. Default 5,000. */
        public Builder maxInstances(int n) {
            this.maxInstances = n;
            return this;
        }

        public Console build() {
            return new Console(runtime, auth, options, notifier, maxInstances);
        }

        /** Builds the console and serves it on its own port. */
        public CompletionStage<ServerBinding> start() {
            Console c = build();
            return Http.get(runtime.system()).newServerAt(options.host(), options.port()).bind(c.route())
                    .thenApply(b -> {
                        log.info("Console at http://{}:{}/", options.host(), b.localAddress().getPort());
                        return b;
                    });
        }
    }

    final Kin runtime;
    final ConsoleAuth auth;
    final Options options;
    final ConsoleSessions sessions;
    final ConsoleReadModel model;
    final Notifier notifier;
    private final ConsoleApi api;
    private final Source<ConsoleReadModel.Change, NotUsed> changes;

    private Console(Kin runtime, ConsoleAuth auth, Options options, Notifier notifier, int maxInstances) {
        this.runtime = runtime;
        this.auth = auth;
        this.options = options;
        this.notifier = notifier;
        if (options.signingKey() == null) {
            log.warn("Console: no signing key given, so a random one is used. Sessions end when this node restarts "
                    + "and are not valid on other nodes. Set Options.withSigningKey for production.");
        }
        if (auth instanceof ConsoleAuth.DevUsers) {
            log.warn("Console: built-in development users are in use. Do not use them in production.");
        }
        this.sessions = new ConsoleSessions(options.signingKey() == null ? ConsoleSessions.randomKey() : options.signingKey(),
                options.sessionLength());
        this.model = new ConsoleReadModel(runtime);
        this.model.load(maxInstances);
        Pair<SourceQueueWithComplete<ConsoleReadModel.Change>, Source<ConsoleReadModel.Change, NotUsed>> p =
                Source.<ConsoleReadModel.Change>queue(1024, OverflowStrategy.dropHead())
                        .toMat(BroadcastHub.of(ConsoleReadModel.Change.class, 256), Keep.both())
                        .run(runtime.system());
        p.second().runWith(org.apache.pekko.stream.javadsl.Sink.ignore(), runtime.system());
        model.onChange(c -> p.first().offer(c));
        this.changes = p.second();
        this.api = new ConsoleApi(this);
        notifier.start(new Notifier.Context(runtime));
    }

    /**
     * What the console's pages read and do, without HTTP, for another way in such as the {@code kin-console-mcp}
     * module. Tool arguments, results and task details are shown as {@link Options#showPayloads()} says.
     */
    public ConsoleOperations operations() {
        return new ConsoleOperations(api, options.showPayloads());
    }

    // ------------------------------------------------------------------------------------------- routes

    /** The console's routes, to serve on its own port or mount in the application's server. */
    public Route route() {
        return respondWithHeaders(securityHeaders(), () -> concat(
                pathSingleSlash(() -> get(() -> resource("index.html", ContentTypes.TEXT_HTML_UTF8))),
                path(PathMatchers.segment("assets").slash(PathMatchers.segment(java.util.regex.Pattern.compile("[A-Za-z0-9._-]+"))),
                        name -> get(() -> asset(name))),
                pathPrefix(PathMatchers.segment("api").slash("v1"), () -> concat(
                        pathPrefix("auth", this::authRoutes),
                        signedIn(p -> concat(
                                path("stream", () -> get(() -> completeOK(changes
                                        .groupedWithin(200, Duration.ofMillis(300))
                                        .map(list -> ServerSentEvent.create(Json.write(topics(list))))
                                        .keepAlive(Duration.ofSeconds(15), ServerSentEvent::heartbeat), toEventStream()))),
                                api.routes(p))))),
                complete(StatusCodes.NOT_FOUND, "Not found")));
    }

    /**
     * Which pages have something new, and no more: everyone signed in gets the same feed, whatever their scope. A page
     * reads what changed through its own request, which checks it.
     */
    private static JsonNode topics(List<ConsoleReadModel.Change> changes) {
        var out = Json.mapper().createArrayNode();
        changes.stream().map(ConsoleReadModel.Change::topic).distinct().forEach(t -> out.addObject().put("topic", t));
        return out;
    }

    private List<HttpHeader> securityHeaders() {
        return List.of(
                RawHeader.create("Content-Security-Policy", "default-src 'self'; img-src 'self' data:; "
                        + "style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"),
                RawHeader.create("X-Content-Type-Options", "nosniff"),
                RawHeader.create("Referrer-Policy", "same-origin"),
                RawHeader.create("X-Frame-Options", "DENY"));
    }

    private Route authRoutes() {
        return concat(
                path("info", () -> get(() -> {
                    ObjectNode o = Json.object().put("kind", auth.kind().name()).put("label", auth.label())
                            .put("title", options.title());
                    if (auth instanceof ConsoleAuth.DevUsers d) {
                        var users = o.putArray("devUsers");
                        d.ids().forEach(users::add);
                    }
                    return json(o);
                })),
                path("login", () -> post(() -> entity(Unmarshaller.entityToString(), body -> {
                    if (auth.kind() != ConsoleAuth.Kind.PASSWORD) return error(StatusCodes.BAD_REQUEST, "This console signs in elsewhere");
                    JsonNode b = Json.parse(body);
                    return onSuccess(auth.signIn(b.path("user").asText(""), b.path("password").asText("")), who -> who
                            .map(this::signInAs)
                            .orElseGet(() -> error(StatusCodes.UNAUTHORIZED, "That name and password do not match")));
                }))),
                path("logout", () -> post(() -> respondWithHeader(clearCookie(ConsoleSessions.COOKIE),
                        () -> json(Json.object().put("signedOut", true))))),
                path("start", () -> get(() -> extractRequest(req -> {
                    if (auth.kind() != ConsoleAuth.Kind.REDIRECT) return redirect("/");
                    String state = sessions.newId();
                    String nonce = sessions.newId();
                    String flow = sessions.sign(Json.write(Json.object().put("state", state).put("nonce", nonce)
                            .put("exp", java.time.Instant.now().plusSeconds(600).getEpochSecond())));
                    return respondWithHeader(cookie(ConsoleSessions.FLOW_COOKIE, flow, Duration.ofMinutes(10), SameSite.Lax),
                            () -> redirect(auth.signInUrl(state, nonce, callbackUrl(req))));
                }))),
                path("callback", () -> get(() -> extractRequest(req -> parameterMap(params -> optionalCookie(ConsoleSessions.FLOW_COOKIE, c -> {
                    Optional<JsonNode> flow = c.flatMap(x -> sessions.verify(x.value())).map(Json::parse);
                    if (flow.isEmpty() || !flow.get().path("state").asText().equals(params.get("state"))
                            || java.time.Instant.now().getEpochSecond() > flow.get().path("exp").asLong()) {
                        return error(StatusCodes.BAD_REQUEST, "The sign-in expired or did not start here. Try again.");
                    }
                    CompletionStage<Optional<Principal>> who = auth.callback(params, flow.get().path("nonce").asText(), callbackUrl(req))
                            .exceptionally(e -> {
                                log.warn("Console: sign-in failed: {}", e.getMessage());
                                return Optional.empty();
                            });
                    return onSuccess(who, p -> p.map(pr -> respondWithHeaders(List.of(
                                    sessionCookie(pr), clearCookie(ConsoleSessions.FLOW_COOKIE)), () -> redirect("/")))
                            .orElseGet(() -> error(StatusCodes.FORBIDDEN, "You signed in, but have no role in this console.")));
                }))))));
    }

    private Route signInAs(Principal p) {
        return respondWithHeader(sessionCookie(p), () -> json(Json.object().put("signedIn", p.id())));
    }

    private String callbackUrl(HttpRequest req) {
        String base = options.publicUrl() != null ? options.publicUrl()
                : req.getUri().scheme() + "://" + req.getUri().host().address()
                + (req.getUri().port() > 0 ? ":" + req.getUri().port() : "");
        return (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + "/api/v1/auth/callback";
    }

    /**
     * The signed-in principal, or 401. A request that changes something must carry the session's CSRF token in
     * {@code X-CSRF-Token}, and an {@code Origin} header, when it has one, must be this console's.
     */
    private Route signedIn(Function<ConsoleApi.Caller, Route> inner) {
        return extractRequest(req -> optionalCookie(ConsoleSessions.COOKIE, c -> {
            if (auth.kind() == ConsoleAuth.Kind.TRUSTED) {
                Map<String, String> headers = new HashMap<>();
                for (HttpHeader h : req.getHeaders()) headers.put(h.lowercaseName(), h.value());
                return signedIn(req, auth.fromHeaders(headers)
                        .map(p -> new ConsoleApi.Caller(p, "trusted:" + p.id(), options.showPayloads())), inner);
            }
            Optional<ConsoleSessions.Session> session = c.flatMap(x -> sessions.read(x.value()));
            if (session.isEmpty()) return signedIn(req, Optional.empty(), inner);
            ConsoleSessions.Session s = session.get();
            CompletionStage<Optional<Principal>> now;
            try {
                now = auth.current(s.principal());
            } catch (RuntimeException e) {
                now = CompletableFuture.failedFuture(e);
            }
            return onComplete(now, roles -> {
                if (roles.isFailure()) {
                    log.warn("Console: could not look up the roles of a signed-in person", roles.failed().get());
                    return error(StatusCodes.SERVICE_UNAVAILABLE, "Your roles could not be checked. Try again.");
                }
                // The session says who it is; the lookup only says what they may do.
                return signedIn(req, roles.get().map(p -> new ConsoleApi.Caller(new Principal(s.principal().id(), p.name(),
                        p.grants()), s.sid(), options.showPayloads())), inner);
            });
        }));
    }

    private Route signedIn(HttpRequest req, Optional<ConsoleApi.Caller> caller, Function<ConsoleApi.Caller, Route> inner) {
        if (caller.isEmpty()) return error(StatusCodes.UNAUTHORIZED, "Sign in first");
        ConsoleApi.Caller who = caller.get();
        boolean changes = !req.method().equals(HttpMethods.GET) && !req.method().equals(HttpMethods.HEAD);
        if (changes) {
            String token = req.getHeader("X-CSRF-Token").map(HttpHeader::value).orElse(null);
            if (!sessions.csrfMatches(who.sid(), token)) return error(StatusCodes.FORBIDDEN, "Missing or wrong CSRF token");
            Optional<String> origin = req.getHeader("Origin").map(HttpHeader::value);
            Optional<String> host = req.getHeader("Host").map(HttpHeader::value);
            if (origin.isPresent() && host.isPresent() && !origin.get().replaceFirst("^https?://", "").equals(host.get())
                    && (options.publicUrl() == null || !options.publicUrl().startsWith(origin.get()))) {
                return error(StatusCodes.FORBIDDEN, "Request from another site");
            }
        }
        return inner.apply(who);
    }

    String csrf(ConsoleApi.Caller c) {
        return sessions.csrf(c.sid());
    }

    private SetCookie sessionCookie(Principal p) {
        return cookie(ConsoleSessions.COOKIE, sessions.issue(p), sessions.length(), SameSite.Strict);
    }

    private SetCookie cookie(String name, String value, Duration maxAge, SameSite sameSite) {
        return SetCookie.create(HttpCookie.create(name, value).withPath("/").withHttpOnly(true)
                .withSecure(options.secureCookies()).withMaxAge(maxAge.toSeconds()).withSameSite(sameSite));
    }

    private SetCookie clearCookie(String name) {
        return SetCookie.create(HttpCookie.create(name, "").withPath("/").withHttpOnly(true)
                .withSecure(options.secureCookies()).withMaxAge(0).withSameSite(SameSite.Strict));
    }

    private Route redirect(String to) {
        return complete(HttpResponse.create().withStatus(StatusCodes.FOUND).addHeader(Location.create(to)));
    }

    // ------------------------------------------------------------------------------------------- helpers

    Route json(JsonNode body) {
        return complete(HttpResponse.create().addHeader(RawHeader.create("Cache-Control", "no-store"))
                .withEntity(HttpEntities.create(ContentTypes.APPLICATION_JSON, Json.write(body))));
    }

    Route error(StatusCode status, String message) {
        return complete(HttpResponse.create().withStatus(status)
                .withEntity(HttpEntities.create(ContentTypes.APPLICATION_JSON, Json.write(Json.object().put("error", message)))));
    }

    /** Completes with the body, or with 403 for a refused action, 400 for a bad request, 404 or 500. */
    Route jsonAsync(CompletionStage<? extends JsonNode> body) {
        CompletionStage<? extends JsonNode> safe;
        try {
            safe = body;
        } catch (RuntimeException e) {
            safe = CompletableFuture.failedFuture(e);
        }
        return completeWithFuture(safe.handle((b, err) -> {
            if (err == null) {
                return HttpResponse.create().addHeader(RawHeader.create("Cache-Control", "no-store"))
                        .withEntity(HttpEntities.create(ContentTypes.APPLICATION_JSON, Json.write(b)));
            }
            Throwable e = err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
            StatusCode status = statusOf(e);
            if (status == StatusCodes.INTERNAL_SERVER_ERROR) log.warn("Console request failed", e);
            return HttpResponse.create().withStatus(status).withEntity(HttpEntities.create(ContentTypes.APPLICATION_JSON,
                    Json.write(Json.object().put("error", String.valueOf(e.getMessage())))));
        }));
    }

    static StatusCode statusOf(Throwable e) {
        if (e instanceof NotAllowedException n) return n.forbidden ? StatusCodes.FORBIDDEN : StatusCodes.BAD_REQUEST;
        if (e instanceof ConsoleApi.NotFound) return StatusCodes.NOT_FOUND;
        if (e instanceof IllegalArgumentException || e instanceof IllegalStateException
                || e instanceof com.fasterxml.jackson.core.JacksonException) return StatusCodes.BAD_REQUEST;
        return StatusCodes.INTERNAL_SERVER_ERROR;
    }

    private Route resource(String name, ContentType type) {
        try (InputStream in = Console.class.getResourceAsStream("/com/provenmap/kin/console/ui/" + name)) {
            if (in == null) return complete(StatusCodes.NOT_FOUND, "The console page is not built");
            return complete(HttpResponse.create().addHeader(RawHeader.create("Cache-Control", "no-cache"))
                    .withEntity(HttpEntities.create(type, in.readAllBytes())));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Route asset(String name) {
        ContentType type = name.endsWith(".js") ? ContentTypes.create(MediaTypes.APPLICATION_JAVASCRIPT, org.apache.pekko.http.javadsl.model.HttpCharsets.UTF_8)
                : name.endsWith(".css") ? ContentTypes.create(MediaTypes.TEXT_CSS, org.apache.pekko.http.javadsl.model.HttpCharsets.UTF_8)
                : name.endsWith(".svg") ? ContentTypes.create(MediaTypes.IMAGE_SVG_XML)
                : name.endsWith(".woff2") ? ContentTypes.create(MediaTypes.FONT_WOFF_2)
                : name.endsWith(".woff") ? ContentTypes.create(MediaTypes.FONT_WOFF)
                : ContentTypes.APPLICATION_OCTET_STREAM;
        try (InputStream in = Console.class.getResourceAsStream("/com/provenmap/kin/console/ui/assets/" + name)) {
            if (in == null) return complete(StatusCodes.NOT_FOUND);
            // Vite names assets by their content, so they can be kept for a long time.
            return complete(HttpResponse.create().addHeader(RawHeader.create("Cache-Control", "public, max-age=31536000, immutable"))
                    .withEntity(HttpEntities.create(type, in.readAllBytes())));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
