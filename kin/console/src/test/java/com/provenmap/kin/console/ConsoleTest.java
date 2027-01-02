package com.provenmap.kin.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.typesafe.config.ConfigFactory;
import com.provenmap.kin.Kin;
import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.agent.AskOptions;
import com.provenmap.kin.approval.ApprovalPolicy;
import com.provenmap.kin.approval.ApprovalRule;
import com.provenmap.kin.console.ConsoleAuth.DevUser;
import com.provenmap.kin.governance.AuditQuery;
import com.provenmap.kin.governance.ConsoleRole;
import com.provenmap.kin.governance.Governance;
import com.provenmap.kin.governance.Principal;
import com.provenmap.kin.governance.RoleGrant;
import com.provenmap.kin.governance.Scope;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.tool.AgentTool;
import com.provenmap.kin.tool.ToolRegistry;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.cluster.MemberStatus;
import org.apache.pekko.cluster.typed.Cluster;
import org.apache.pekko.cluster.typed.Join;
import org.apache.pekko.http.javadsl.ServerBinding;
import org.apache.pekko.persistence.testkit.PersistenceTestKitPlugin;
import org.apache.pekko.persistence.testkit.PersistenceTestKitSnapshotPlugin;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static com.provenmap.kin.model.ScriptedModelGateway.callTool;
import static com.provenmap.kin.model.ScriptedModelGateway.hasToolResult;
import static com.provenmap.kin.model.ScriptedModelGateway.lastUserText;
import static com.provenmap.kin.model.ScriptedModelGateway.reply;
import static org.assertj.core.api.Assertions.assertThat;

class ConsoleTest {

    static ActorTestKit kit;
    static Kin runtime;
    static ServerBinding binding;
    static final com.provenmap.kin.robot.SimulatedFleet fleet = new com.provenmap.kin.robot.SimulatedFleet(
            List.of(new com.provenmap.kin.robot.RobotInfo("cart-1", List.of(com.provenmap.kin.participant.Capability.of("carry")), "dock")),
            Duration.ofMillis(300), null);
    static String base;
    static final AtomicInteger refunds = new AtomicInteger();
    static final List<Notifier.Notice> notices = new java.util.concurrent.CopyOnWriteArrayList<>();

    public static class Shop {
        @AgentTool(description = "Refunds an order")
        public Map<String, Object> issueRefund(String orderId, double amount) {
            refunds.incrementAndGet();
            return Map.of("refunded", amount, "orderId", orderId);
        }
    }

    @BeforeAll
    static void start() throws Exception {
        kit = ActorTestKit.create(ConfigFactory.parseString("""
                pekko.actor.provider = cluster
                pekko.remote.artery.canonical.hostname = 127.0.0.1
                pekko.remote.artery.canonical.port = 0
                pekko.cluster.jmx.multi-mbeans-in-same-jvm = on
                pekko.cluster.sharding.distributed-data.durable.keys = []
                pekko.loggers = ["org.apache.pekko.event.slf4j.Slf4jLogger"]
                pekko.logging-filter = "org.apache.pekko.event.slf4j.Slf4jLoggingFilter"
                kin.query-plugin-id = "pekko.persistence.testkit.query"
                """).withFallback(PersistenceTestKitPlugin.getInstance().config())
                .withFallback(PersistenceTestKitSnapshotPlugin.config()).withFallback(ConfigFactory.load()));
        Cluster cluster = Cluster.get(kit.system());
        cluster.manager().tell(Join.create(cluster.selfMember().address()));
        long deadline = System.currentTimeMillis() + 10_000;
        while (cluster.selfMember().status() != MemberStatus.up() && System.currentTimeMillis() < deadline) Thread.sleep(25);
        // The refunder refunds the amount it is asked for: "refund R1 120".
        ScriptedModelGateway model = new ScriptedModelGateway(r -> {
            if (hasToolResult(r, "issue_refund")) return reply(r, "Done");
            String[] words = lastUserText(r).split(" ");
            return callTool(r, "The parcel arrived broken.", "issue_refund",
                    Map.of("orderId", words[1], "amount", Double.parseDouble(words[2])));
        });
        runtime = Kin.builder(kit.system())
                .extension(Governance.extension())
                .people(new com.provenmap.kin.participant.StaticPersonDirectory(List.of(
                        new com.provenmap.kin.participant.Person("p-77", "Test Person", List.of(), null))))
                .fleet(fleet.type(), fleet)
                .modelGateway(model)
                .tools(new ToolRegistry().registerAnnotated(new Shop()))
                .approvalPolicy(new ApprovalPolicy() {
                    @Override
                    public JsonNode limits(String agentType) {
                        return Json.object().put("refundLimit", 50);
                    }
                })
                .agent(AgentDefinition.builder("refunder", "1").systemPrompt("refund", "1", "Refund orders.").model("m")
                        .tool("issue_refund", ApprovalRule.above("args.amount > limits.refundLimit", "finance")).build())
                .start();
        binding = Console.builder(runtime, ConsoleAuth.devUsers(
                        DevUser.of("ana", "pw-a", RoleGrant.of(ConsoleRole.ADMIN)),
                        DevUser.of("finn", "pw-f", RoleGrant.of(ConsoleRole.APPROVER, Scope.role("finance").upTo("500"))),
                        DevUser.of("sam", "pw-s", RoleGrant.of(ConsoleRole.APPROVER, Scope.role("ops"))),
                        DevUser.of("vic", "pw-v", RoleGrant.of(ConsoleRole.VIEWER)),
                        DevUser.of("pia", "pw-p", RoleGrant.of(ConsoleRole.POLICY_ADMIN)),
                        DevUser.of("olu", "pw-o", RoleGrant.of(ConsoleRole.OPERATOR)),
                        DevUser.of("pat", "pw-t", RoleGrant.of(ConsoleRole.POLICY_ADMIN)),
                        DevUser.of("rae", "pw-r", RoleGrant.of(ConsoleRole.VIEWER, Scope.agent("refunder"))),
                        DevUser.of("nia", "pw-n", RoleGrant.of(ConsoleRole.VIEWER, Scope.agent("another"))),
                        DevUser.of("zed", "pw-z"),
                        DevUser.of("wes", "pw-w", RoleGrant.of(ConsoleRole.VIEWER, Scope.workflow("s-mine"))),
                        DevUser.of("oda", "pw-d", RoleGrant.of(ConsoleRole.OPERATOR, Scope.workflow("s-mine"))),
                        DevUser.of("wyn", "pw-y", RoleGrant.of(ConsoleRole.POLICY_ADMIN, Scope.workflow("s-mine")))))
                .notifier(new Notifier() {
                    @Override
                    public void reviewRequested(Notice n) {
                        notices.add(n);
                    }
                })
                .options(Console.Options.local(0).withTitle("Test console"))
                .start().toCompletableFuture().get(10, TimeUnit.SECONDS);
        base = "http://127.0.0.1:" + binding.localAddress().getPort() + "/";
    }

    @AfterAll
    static void stop() {
        binding.unbind().toCompletableFuture().join();
        fleet.stop();
        kit.shutdownTestKit();
    }

    /** One browser: its own cookies and CSRF token. */
    static final class User {
        final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        String csrf = "";

        HttpResponse<String> get(String path) throws Exception {
            return http.send(HttpRequest.newBuilder(URI.create(base + path)).build(), HttpResponse.BodyHandlers.ofString());
        }

        JsonNode json(String path) throws Exception {
            HttpResponse<String> r = get(path);
            assertThat(r.statusCode()).as(path + ": " + r.body()).isEqualTo(200);
            return Json.parse(r.body());
        }

        HttpResponse<String> post(String path, String body) throws Exception {
            return post(path, body, csrf, null);
        }

        HttpResponse<String> post(String path, String body, String token, String origin) throws Exception {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).POST(HttpRequest.BodyPublishers.ofString(body))
                    .header("Content-Type", "application/json");
            if (token != null) b.header("X-CSRF-Token", token);
            if (origin != null) b.header("Origin", origin);
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        }

        User signIn(String user, String password) throws Exception {
            HttpResponse<String> r = post("api/v1/auth/login", Json.write(Json.object().put("user", user).put("password", password)), null, null);
            assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
            assertThat(r.headers().allValues("set-cookie").get(0)).contains("HttpOnly").contains("SameSite=Strict");
            csrf = json("api/v1/me").path("csrf").asText();
            return this;
        }
    }

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    static void waitUntil(BooleanSupplier ok) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!ok.getAsBoolean() && System.currentTimeMillis() < deadline) Thread.sleep(50);
        assertThat(ok.getAsBoolean()).isTrue();
    }

    static List<String> ids(JsonNode list) {
        List<String> out = new ArrayList<>();
        list.path("items").forEach(i -> out.add(i.path("id").asText()));
        return out;
    }

    @Test
    void approversDecideFromTheConsoleWithinTheirScope() throws Exception {
        User nobody = new User();
        assertThat(nobody.get("api/v1/me").statusCode()).isEqualTo(401);
        assertThat(nobody.json("api/v1/auth/info").path("devUsers").toString()).contains("finn");
        assertThat(nobody.post("api/v1/auth/login", "{\"user\":\"finn\",\"password\":\"nope\"}", null, null).statusCode()).isEqualTo(401);
        assertThat(nobody.get("").body()).contains("<div id=\"app\">");

        User finn = new User().signIn("finn", "pw-f");
        User sam = new User().signIn("sam", "pw-s");
        User vic = new User().signIn("vic", "pw-v");
        User ana = new User().signIn("ana", "pw-a");
        assertThat(finn.json("api/v1/me").path("can").path("approve").asBoolean()).isTrue();
        assertThat(vic.json("api/v1/me").path("can").path("approve").asBoolean()).isFalse();

        int refundsBefore = refunds.get();
        for (String[] r : new String[][]{{"c-1", "R1 120"}, {"c-2", "R2 80"}, {"c-3", "R3 700"}}) {
            runtime.agents().ask("refunder", r[0], Json.text("refund " + r[1]), AskOptions.defaults().timeout(Duration.ofMinutes(1)));
        }
        waitUntil(() -> {
            try {
                return ana.json("api/v1/approvals?view=all").path("items").size() == 3;
            } catch (Exception e) {
                return false;
            }
        });

        // Finn decides finance approvals up to 500: two of three. Finn cannot see the one above that limit.
        JsonNode mine = finn.json("api/v1/approvals?view=mine");
        assertThat(mine.path("items").size()).isEqualTo(2);
        assertThat(mine.toString()).contains("amount 120").containsPattern("amount 80[,\"]").doesNotContain("amount 700");
        assertThat(finn.json("api/v1/approvals?view=all").path("items").size()).isEqualTo(2);
        assertThat(vic.json("api/v1/approvals?view=all").path("items").size()).isEqualTo(3);
        assertThat(vic.json("api/v1/approvals?view=mine").path("items").size()).isZero();
        assertThat(sam.json("api/v1/approvals?view=mine").path("items").size()).isZero();

        String big = ids(ana.json("api/v1/approvals?view=all")).stream()
                .filter(id -> id.contains("c-3")).findFirst().orElseThrow();
        JsonNode detail = ana.json("api/v1/approvals/" + enc(big));
        assertThat(detail.path("why").asText()).contains("args.amount > limits.refundLimit").contains("amount is 700")
                .contains("refundLimit is 50");
        assertThat(detail.path("inputSchema").path("properties").has("amount")).isTrue();
        assertThat(detail.path("effects").path("REJECT").asText()).contains("not made");
        assertThat(detail.path("reason").asText()).contains("broken");
        assertThat(finn.get("api/v1/approvals/" + enc(big)).statusCode()).isEqualTo(403);

        String r120 = ids(mine).stream().filter(id -> id.contains("c-1")).findFirst().orElseThrow();
        String r80 = ids(mine).stream().filter(id -> id.contains("c-2")).findFirst().orElseThrow();
        // Changes need the CSRF token, and must come from this console's own pages.
        assertThat(finn.post("api/v1/approvals/" + enc(r120) + "/decide", "{\"decision\":\"APPROVE\"}", null, null).statusCode()).isEqualTo(403);
        assertThat(finn.post("api/v1/approvals/" + enc(r120) + "/decide", "{\"decision\":\"APPROVE\"}", finn.csrf, "http://evil.example").statusCode()).isEqualTo(403);
        assertThat(finn.post("api/v1/approvals/" + enc(r120) + "/decide", "{\"decision\":\"APPROVE\"}", vic.csrf, null).statusCode()).isEqualTo(403);
        // A rejection needs a reason; someone outside the role is refused.
        assertThat(finn.post("api/v1/approvals/" + enc(r120) + "/decide", "{\"decision\":\"REJECT\"}").statusCode()).isEqualTo(400);
        assertThat(sam.post("api/v1/approvals/" + enc(r80) + "/decide", "{\"decision\":\"APPROVE\"}").statusCode()).isEqualTo(403);
        assertThat(vic.post("api/v1/approvals/" + enc(r80) + "/claim", "{}").statusCode()).isEqualTo(403);

        HttpResponse<String> claimed = finn.post("api/v1/approvals/" + enc(r120) + "/claim", "{}");
        assertThat(claimed.statusCode()).as(claimed.body()).isEqualTo(200);
        waitUntil(() -> {
            try {
                return ana.json("api/v1/approvals/" + enc(r120)).path("claimedBy").asText().contains("finn");
            } catch (Exception e) {
                return false;
            }
        });
        HttpResponse<String> ok = finn.post("api/v1/approvals/" + enc(r120) + "/decide", "{\"decision\":\"APPROVE\"}");
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
        assertThat(Json.parse(ok.body()).path("done").asBoolean()).as(ok.body()).isTrue();
        HttpResponse<String> bulk = finn.post("api/v1/approvals/bulk", "{\"ids\":[\"" + r80 + "\"],\"decision\":\"APPROVE\"}");
        assertThat(Json.parse(bulk.body()).path("done").asInt()).as(bulk.body()).isEqualTo(1);
        waitUntil(() -> refunds.get() == refundsBefore + 2);
        HttpResponse<String> rejected = ana.post("api/v1/approvals/" + enc(big) + "/decide",
                "{\"decision\":\"REJECT\",\"note\":\"Above what we refund without a return\"}");
        assertThat(Json.parse(rejected.body()).path("done").asBoolean()).as(rejected.body()).isTrue();
        assertThat(refunds.get()).isEqualTo(refundsBefore + 2);

        // Every decision is in the audit log with who made it; refusals too.
        Principal auditor = Principal.of("auditor", RoleGrant.of(ConsoleRole.ADMIN));
        waitUntil(() -> Governance.of(runtime).audit(auditor, AuditQuery.lastDays(1)).toCompletableFuture().join().stream()
                .filter(e -> e.action().equals("DECIDE_TASK")).count() >= 4);
        var entries = Governance.of(runtime).audit(auditor, AuditQuery.lastDays(1)).toCompletableFuture().join();
        assertThat(entries).anyMatch(e -> e.by().equals("finn") && e.action().equals("DECIDE_TASK") && e.outcome().equals("DONE"));
        assertThat(entries).anyMatch(e -> e.by().equals("sam") && e.outcome().equals("REFUSED"));
        assertThat(entries).anyMatch(e -> e.by().equals("ana") && e.reason().contains("Above what we refund"));

        JsonNode home = ana.json("api/v1/home");
        assertThat(home.has("approvals")).isTrue();
        assertThat(ana.json("api/v1/search?q=refund").toString()).contains("\"kind\":\"agent\"").contains("refunder");
        assertThat(ana.post("api/v1/auth/logout", "{}").statusCode()).isEqualTo(200);
    }

    @Test
    void movingAnAgentFromLimitedToApproveIsPreviewedAppliedAndReverted() throws Exception {
        User vic = new User().signIn("vic", "pw-v");
        User pia = new User().signIn("pia", "pw-p");
        User olu = new User().signIn("olu", "pw-o");
        User ana = new User().signIn("ana", "pw-a");

        // Two refunds under the limit of 50 run at once; two above it ask finance.
        for (String[] r : new String[][]{{"p-1", "P1 10"}, {"p-2", "P2 30"}, {"p-3", "P3 60"}, {"p-4", "P4 90"}}) {
            runtime.agents().ask("refunder", r[0], Json.text("refund " + r[1]), AskOptions.defaults().timeout(Duration.ofMinutes(1)));
        }
        waitUntil(() -> pending("/p-").size() == 2);
        try {
            waitUntil(() -> {
                try {
                    return vic.json("api/v1/agents").path("agents").get(0).path("turns").asInt() >= 2;
                } catch (Exception e) {
                    return false;
                }
            });

            // The agents list and page.
            JsonNode agents = vic.json("api/v1/agents");
            JsonNode row = agents.path("agents").get(0);
            assertThat(row.path("type").asText()).isEqualTo("refunder");
            assertThat(row.path("state").asText()).isEqualTo("running");
            assertThat(row.path("autonomy").asText()).isEqualTo("LIMITED");
            assertThat(row.path("openApprovals").asInt()).isGreaterThanOrEqualTo(2);
            assertThat(agents.path("mayOperate").asBoolean()).isFalse();
            JsonNode page = vic.json("api/v1/agents/refunder");
            JsonNode tool = page.path("versions").get(0).path("tools").get(0);
            assertThat(tool.path("tool").asText()).isEqualTo("issue_refund");
            assertThat(tool.path("declared").path("mode").asText()).isEqualTo("ASK_ABOVE_LIMIT");
            assertThat(tool.path("effective").path("mode").asText()).isEqualTo("ASK_ABOVE_LIMIT");
            assertThat(page.path("recentTurns").size()).isGreaterThanOrEqualTo(2);
            assertThat(vic.get("api/v1/agents/nobody").statusCode()).isEqualTo(404);

            // The preview: what Approve would have asked, recounted from the journal.
            String toApprove = "{\"changes\":[{\"change\":\"autonomy\",\"agentType\":\"refunder\",\"level\":\"APPROVE\"}]";
            JsonNode pv = pia.json("api/v1/policy");
            long before = pv.path("version").asLong();
            HttpResponse<String> pr = pia.post("api/v1/policy/preview", toApprove + "}");
            assertThat(pr.statusCode()).as(pr.body()).isEqualTo(200);
            JsonNode preview = Json.parse(pr.body());
            JsonNode r = preview.path("agents").get(0);
            int calls = r.path("calls").asInt();
            assertThat(calls).isGreaterThanOrEqualTo(4);
            assertThat(r.path("askedNow").asInt()).isEqualTo(r.path("askedActually").asInt()).isLessThan(calls);
            assertThat(r.path("askedAfter").asInt()).isEqualTo(calls);
            assertThat(r.path("byAutonomy").path("FULL").asInt()).isZero();
            assertThat(r.path("byAutonomy").path("LIMITED").asInt()).isEqualTo(r.path("askedNow").asInt());
            assertThat(r.path("byAutonomy").path("SUGGEST").asInt()).isEqualTo(calls);
            assertThat(r.path("examples").toString()).contains("\"before\":\"runs\"").contains("\"after\":\"asks\"");
            assertThat(preview.path("diff").toString()).contains("autonomy.refunder").contains("APPROVE");
            assertThat(preview.path("loosens").asBoolean()).isFalse();

            // Changing needs the role and a reason; then it applies and every node has it.
            assertThat(vic.post("api/v1/policy/change", toApprove + ",\"reason\":\"x\"}").statusCode()).isEqualTo(403);
            assertThat(pia.post("api/v1/policy/change", toApprove + "}").statusCode()).isEqualTo(400);
            HttpResponse<String> changed = pia.post("api/v1/policy/change", toApprove
                    + ",\"expectedVersion\":" + before + ",\"reason\":\"New refund flow, watch it for a week\"}");
            assertThat(changed.statusCode()).as(changed.body()).isEqualTo(200);
            assertThat(Json.parse(changed.body()).path("done").asBoolean()).as(changed.body()).isTrue();
            // A second change based on the old version is refused: someone else changed it meanwhile.
            assertThat(Json.parse(pia.post("api/v1/policy/change", toApprove + ",\"expectedVersion\":" + before
                    + ",\"reason\":\"again\"}").body()).path("done").asBoolean()).isFalse();
            JsonNode now = vic.json("api/v1/policy");
            assertThat(now.path("version").asLong()).isEqualTo(before + 1);
            assertThat(now.path("agents").get(0).path("autonomy").asText()).isEqualTo("APPROVE");
            assertThat(now.path("nodes").size()).isEqualTo(1);
            assertThat(now.path("nodes").get(0).path("current").asBoolean()).isTrue();

            // A small refund now asks too.
            runtime.agents().ask("refunder", "p-5", Json.text("refund P5 5"), AskOptions.defaults().timeout(Duration.ofMinutes(1)));
            waitUntil(() -> pending("/p-5").size() == 1);

            // History, then revert to the version before.
            JsonNode history = vic.json("api/v1/policy/history");
            JsonNode newest = history.path("versions").get(0);
            assertThat(newest.path("by").asText()).isEqualTo("pia");
            assertThat(newest.path("reason").asText()).contains("New refund flow");
            assertThat(newest.path("diff").toString()).contains("autonomy.refunder").contains("APPROVE");
            HttpResponse<String> reverted = pia.post("api/v1/policy/revert", "{\"toVersion\":" + before
                    + ",\"expectedVersion\":" + (before + 1) + ",\"reason\":\"Too many asks\"}");
            // Going back gives the agent more room again, so a second person has to agree.
            JsonNode waiting = Json.parse(reverted.body()).path("after");
            assertThat(waiting.path("status").asText()).as(reverted.body()).isEqualTo("WAITING_REVIEW");
            assertThat(notices).anyMatch(n -> n.id().equals(waiting.path("id").asText()));
            assertThat(vic.json("api/v1/policy").path("agents").get(0).path("autonomy").asText()).isEqualTo("APPROVE");
            String review = "api/v1/policy/proposals/" + waiting.path("id").asText() + "/review";
            assertThat(Json.parse(pia.post(review, "{\"approve\":true}").body()).path("done").asBoolean()).isFalse();
            HttpResponse<String> agreed = ana.post(review, "{\"approve\":true}");
            assertThat(Json.parse(agreed.body()).path("done").asBoolean()).as(agreed.body()).isTrue();
            waitUntil(() -> autonomy().equals("LIMITED"));
            // Making it stricter again applies at once, and so does undoing that in code.
            HttpResponse<String> stricter = pia.post("api/v1/policy/revert", "{\"toVersion\":" + (before + 1)
                    + ",\"reason\":\"Strict after all\"}");
            assertThat(Json.parse(stricter.body()).path("done").asBoolean()).as(stricter.body()).isTrue();
            assertThat(vic.json("api/v1/policy/history").path("versions").get(0).path("revertedTo").asLong()).isEqualTo(before + 1);
            Governance.of(runtime).revertPolicy(Principal.of("ana", RoleGrant.of(ConsoleRole.ADMIN)), before, -1, "Test")
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);

            // Pause with a reason shows on the agents list; resume.
            assertThat(vic.post("api/v1/agents/refunder/pause", "{\"reason\":\"x\"}").statusCode()).isEqualTo(403);
            assertThat(olu.post("api/v1/agents/refunder/pause", "{\"reason\":\"Carrier outage\"}").statusCode()).isEqualTo(200);
            waitUntil(() -> {
                try {
                    JsonNode a = vic.json("api/v1/agents").path("agents").get(0);
                    return a.path("state").asText().equals("paused") && "Carrier outage".equals(a.path("pausedReason").asText());
                } catch (Exception e) {
                    return false;
                }
            });
            assertThat(olu.post("api/v1/agents/refunder/resume", "{}").statusCode()).isEqualTo(200);
            waitUntil(() -> {
                try {
                    return vic.json("api/v1/agents").path("agents").get(0).path("state").asText().equals("running");
                } catch (Exception e) {
                    return false;
                }
            });

            // Both policy changes are audited with their reasons.
            Principal auditor = Principal.of("auditor", RoleGrant.of(ConsoleRole.ADMIN));
            var entries = Governance.of(runtime).audit(auditor, AuditQuery.lastDays(1)).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThat(entries).anyMatch(e -> e.action().equals("CHANGE_POLICY") && e.reason().contains("New refund flow"));
            assertThat(entries).anyMatch(e -> e.action().equals("REVERT_POLICY") && e.reason().equals("Strict after all"));
        } finally {
            // Leave the agent running, the policy as it was and no approvals behind for the other test.
            runtime.agents().resume("refunder", "test").toCompletableFuture().get(5, TimeUnit.SECONDS);
            if (Governance.of(runtime).policyInForce().autonomyOf("refunder") != com.provenmap.kin.governance.Autonomy.LIMITED) {
                Governance.of(runtime).changePolicy(Principal.of("ana", RoleGrant.of(ConsoleRole.ADMIN)),
                        List.of(new com.provenmap.kin.governance.PolicyChange.SetAutonomy("refunder", null)), -1, "Test over")
                        .toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
            for (String id : pending("/p-")) {
                ana.post("api/v1/approvals/" + enc(id) + "/decide", "{\"decision\":\"REJECT\",\"note\":\"Test over\"}");
            }
            waitUntil(() -> pending("/p-").isEmpty());
        }
    }

    static List<String> pending(String sourcePart) {
        try {
            return runtime.tasks().pending(null).toCompletableFuture().get(5, TimeUnit.SECONDS).stream()
                    .filter(t -> t.task().source() != null && t.task().source().contains(sourcePart))
                    .map(t -> t.task().taskId()).toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    static String stepOf(String instanceId, String nodeId) throws Exception {
        return runtime.workflows().status(instanceId).toCompletableFuture().get(5, TimeUnit.SECONDS).active().stream()
                .filter(p -> p.nodeId().equals(nodeId)).findFirst().orElseThrow().stepKey();
    }

    static String statusOf(String instanceId) {
        try {
            return runtime.workflows().status(instanceId).toCompletableFuture().get(5, TimeUnit.SECONDS).status().name();
        } catch (Exception e) {
            return "?";
        }
    }

    @Test
    void theStepEditorIsToldWhatAStepCanUse() throws Exception {
        User vic = new User().signIn("vic", "pw-v");
        JsonNode parts = vic.json("api/v1/workflow-parts");
        assertThat(parts.path("agents").findValuesAsText("name")).contains("refunder");
        JsonNode refund = null;
        for (JsonNode t : parts.path("tools")) if ("issue_refund".equals(t.path("name").asText())) refund = t;
        assertThat(refund).isNotNull();
        assertThat(refund.path("inputs").findValuesAsText("name")).contains("orderId", "amount");
        assertThat(refund.path("readOnly").asBoolean()).isFalse();
        // The role that approves refunds, from the agent's tool rule.
        assertThat(parts.path("roles").toString()).contains("finance");
        assertThat(new User().get("api/v1/workflow-parts").statusCode()).isEqualTo(401);
    }

    @Test
    void operatorsRunWorkflowsFromTheConsoleAndEveryActionIsAudited() throws Exception {
        User vic = new User().signIn("vic", "pw-v");
        User pia = new User().signIn("pia", "pw-p");
        User olu = new User().signIn("olu", "pw-o");
        User ana = new User().signIn("ana", "pw-a");

        // Publishing checks the spec first; errors name the node.
        String bad = "{\"schemaVersion\":\"1\",\"id\":\"c-review\",\"start\":\"review\",\"nodes\":[{\"id\":\"review\",\"type\":\"human\",\"role\":\"ops\",\"title\":\"Check it\",\"next\":\"nowhere\"}]}";
        JsonNode checked = Json.parse(pia.post("api/v1/workflows/validate", "{\"spec\":" + bad + "}").body());
        assertThat(checked.path("valid").asBoolean()).isFalse();
        assertThat(checked.path("errors").toString()).contains("review");
        String good = bad.replace("\"next\":\"nowhere\"}]", "\"next\":\"done\"},{\"id\":\"done\",\"type\":\"end\"}]");
        assertThat(olu.post("api/v1/workflows/publish", "{\"spec\":" + good + ",\"reason\":\"x\"}").statusCode()).isEqualTo(403);
        HttpResponse<String> published = pia.post("api/v1/workflows/publish", "{\"spec\":" + good + ",\"reason\":\"First review flow\"}");
        assertThat(Json.parse(published.body()).path("done").asBoolean()).as(published.body()).isTrue();
        JsonNode spec = vic.json("api/v1/workflows/c-review");
        assertThat(spec.path("version").asInt()).isEqualTo(1);
        assertThat(spec.path("spec").path("nodes").size()).isEqualTo(2);

        for (String id : List.of("w-1", "w-2")) {
            runtime.workflows().start("c-review", id, Json.object(), com.provenmap.kin.workflow.StartOptions.defaults().subject("cust-" + id))
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
        waitUntil(() -> {
            try {
                return vic.json("api/v1/instances?workflow=c-review").path("total").asInt() == 2;
            } catch (Exception e) {
                return false;
            }
        });
        assertThat(vic.json("api/v1/workflows").path("workflows").toString()).contains("c-review");
        assertThat(vic.json("api/v1/instances?workflow=c-review&subject=cust-w-1").path("total").asInt()).isEqualTo(1);
        assertThat(vic.json("api/v1/instances?status=COMPLETED&workflow=c-review").path("total").asInt()).isZero();

        // The instance page: status, spec, open task, and what the caller may do.
        waitUntil(() -> {
            try {
                return vic.json("api/v1/instances/w-1").path("tasks").size() == 1;
            } catch (Exception e) {
                return false;
            }
        });
        JsonNode inst = vic.json("api/v1/instances/w-1");
        assertThat(inst.path("may").path("cancel").asBoolean()).isFalse();
        assertThat(inst.path("spec").path("id").asText()).isEqualTo("c-review");
        assertThat(vic.get("api/v1/instances/nope").statusCode()).isEqualTo(404);
        String taskId = inst.path("tasks").get(0).path("taskId").asText();

        // Reassign the task, retry and skip the step: each needs a reason.
        assertThat(olu.post("api/v1/tasks/" + enc(taskId) + "/reassign", "{\"to\":\"p-9\"}").statusCode()).isEqualTo(400);
        HttpResponse<String> moved = olu.post("api/v1/tasks/" + enc(taskId) + "/reassign", "{\"to\":\"p-9\",\"reason\":\"Sam is out\"}");
        assertThat(Json.parse(moved.body()).path("done").asBoolean()).as(moved.body()).isTrue();
        String step = stepOf("w-1", "review");
        HttpResponse<String> retried = olu.post("api/v1/instances/w-1/retry", "{\"stepKey\":\"" + step + "\",\"reason\":\"Stuck in the inbox\"}");
        assertThat(Json.parse(retried.body()).path("done").asBoolean()).as(retried.body()).isTrue();
        HttpResponse<String> skipped = olu.post("api/v1/instances/w-1/skip", "{\"stepKey\":\"" + stepOf("w-1", "review")
                + "\",\"output\":{\"decision\":\"APPROVE\"},\"reason\":\"Checked on the phone\"}");
        assertThat(Json.parse(skipped.body()).path("done").asBoolean()).as(skipped.body()).isTrue();
        waitUntil(() -> statusOf("w-1").equals("COMPLETED"));

        // Cancel: refused without the role, and without a reason.
        assertThat(vic.post("api/v1/instances/w-2/cancel", "{\"reason\":\"x\"}").statusCode()).isEqualTo(403);
        assertThat(olu.post("api/v1/instances/w-2/cancel", "{}").statusCode()).isEqualTo(400);
        assertThat(Json.parse(olu.post("api/v1/instances/w-2/cancel", "{\"reason\":\"Customer withdrew\"}").body()).path("done").asBoolean()).isTrue();
        waitUntil(() -> statusOf("w-2").equals("CANCELLED"));

        // Participants, triggers and robots are listed.
        JsonNode parts = vic.json("api/v1/participants");
        assertThat(parts.has("people")).isTrue();
        assertThat(parts.has("robots")).isTrue();
        assertThat(parts.has("triggers")).isTrue();

        // The audit log: search, and CSV export.
        waitUntil(() -> {
            try {
                return ana.json("api/v1/audit?action=CANCEL_WORKFLOW").path("entries").toString().contains("Customer withdrew");
            } catch (Exception e) {
                return false;
            }
        });
        JsonNode skips = ana.json("api/v1/audit?action=SKIP_STEP&by=olu");
        assertThat(skips.path("entries").get(0).path("reason").asText()).isEqualTo("Checked on the phone");
        HttpResponse<String> csv = ana.get("api/v1/audit.csv?by=olu");
        assertThat(csv.statusCode()).isEqualTo(200);
        assertThat(csv.headers().firstValue("content-type").orElse("")).contains("text/csv");
        assertThat(csv.body()).startsWith("at,by,action,").contains("REASSIGN_TASK").contains("Sam is out");
        assertThat(ConsoleOps.cell("=HYPERLINK(1)")).isEqualTo("'=HYPERLINK(1)");
        assertThat(ConsoleOps.cell("a,b")).isEqualTo("\"a,b\"");

        // Erasure: the preview needs the admin role and lists what goes; the erase needs the typed id.
        runtime.agents().ask("refunder", "e-1", Json.text("refund E1 5"),
                AskOptions.defaults().subject("cust-e").timeout(Duration.ofMinutes(1))).toCompletableFuture().get(20, TimeUnit.SECONDS);
        assertThat(olu.get("api/v1/subjects/cust-e/preview").statusCode()).isEqualTo(403);
        waitUntil(() -> {
            try {
                return ana.json("api/v1/subjects/cust-e/preview").path("sessions").toString().contains("refunder|e-1");
            } catch (Exception e) {
                return false;
            }
        });
        JsonNode preview = ana.json("api/v1/subjects/cust-e/preview");
        assertThat(preview.path("payloads").asInt()).isGreaterThan(0);
        assertThat(ana.post("api/v1/subjects/cust-e/erase", "{\"confirmation\":\"cust-x\",\"reason\":\"Customer asked\"}").statusCode()).isEqualTo(400);
        HttpResponse<String> erased = ana.post("api/v1/subjects/cust-e/erase", "{\"confirmation\":\"cust-e\",\"reason\":\"Customer asked\"}");
        assertThat(Json.parse(erased.body()).path("done").asBoolean()).as(erased.body()).isTrue();
        assertThat(ana.json("api/v1/subjects/cust-e/preview").path("payloads").asInt()).isZero();
        assertThat(ana.json("api/v1/subjects/cust-w-1/preview").path("instances").toString()).contains("w-1");
    }

    static String autonomy() {
        return Governance.of(runtime).policyInForce().autonomyOf("refunder").name();
    }

    @Test
    void aViewerScopedToAnAgentOpensThatAgentsPageAndNoOther() throws Exception {
        Principal ana = Principal.of("ana", RoleGrant.of(ConsoleRole.ADMIN));
        var hidden = new com.provenmap.kin.governance.PolicyChange.SetLimits("another", Json.object().put("hidden-limit", 1));
        Governance.of(runtime).changePolicy(ana, List.of(hidden), -1, "test").toCompletableFuture().get(5, TimeUnit.SECONDS);
        try {
            User rae = new User().signIn("rae", "pw-r");
            JsonNode page = rae.json("api/v1/agents/refunder");
            assertThat(page.path("type").asText()).isEqualTo("refunder");
            assertThat(page.path("policy").path("autonomy").asText()).isEqualTo("LIMITED");
            assertThat(page.path("mayOperate").asBoolean()).isFalse();
            assertThat(page.toString()).doesNotContain("hidden-limit");
            // They see how many approvals wait for the agent, and not the approvals, which are scoped by role.
            runtime.agents().ask("refunder", "rae-1", Json.text("refund A1 99"), AskOptions.defaults().timeout(Duration.ofMinutes(1)));
            waitUntil(() -> pending("/rae-1").size() == 1);
            assertThat(rae.json("api/v1/agents/refunder").path("openApprovals").asInt()).isEqualTo(pending("agent:refunder/").size());
            assertThat(rae.json("api/v1/agents").path("agents").get(0).path("openApprovals").asInt()).isPositive();
            assertThat(rae.json("api/v1/approvals?view=all").path("items").size()).isZero();
            // The whole policy stays closed to them, and the page to people without this agent in scope.
            assertThat(rae.get("api/v1/policy").statusCode()).isEqualTo(403);
            assertThat(new User().signIn("nia", "pw-n").get("api/v1/agents/refunder").statusCode()).isEqualTo(403);
            assertThat(new User().signIn("finn", "pw-f").get("api/v1/agents/refunder").statusCode()).isEqualTo(403);
        } finally {
            for (String id : pending("/rae-1")) Governance.of(runtime).decide(ana, id,
                    com.provenmap.kin.approval.Decision.Kind.REJECT, "test over", null).toCompletableFuture().get(5, TimeUnit.SECONDS);
            waitUntil(() -> pending("/rae-1").isEmpty());
            Governance.of(runtime).changePolicy(ana, List.of(new com.provenmap.kin.governance.PolicyChange.SetLimits("another", null)),
                    -1, "test over").toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void openingAnApprovalAndExportingTheLogAreRecordedAndSoIsARefusal() throws Exception {
        Principal auditor = Principal.of("auditor", RoleGrant.of(ConsoleRole.ADMIN));
        runtime.agents().ask("refunder", "read-1", Json.text("refund A2 700"), AskOptions.defaults().subject("cust-44")
                .timeout(Duration.ofMinutes(1)));
        waitUntil(() -> pending("/read-1").size() == 1);
        String id = pending("/read-1").get(0);
        try {
            User vic = new User().signIn("vic", "pw-v");
            assertThat(vic.json("api/v1/approvals/" + enc(id)).path("args").path("amount").asInt()).isEqualTo(700);
            vic.json("api/v1/approvals/" + enc(id));
            assertThat(new User().signIn("finn", "pw-f").get("api/v1/approvals/" + enc(id)).statusCode()).isEqualTo(403);
            assertThat(vic.get("api/v1/audit.csv").statusCode()).isEqualTo(200);
            assertThat(new User().signIn("zed", "pw-z").get("api/v1/audit.csv").statusCode()).isEqualTo(403);

            waitUntil(() -> reads(auditor, id).size() == 2 && reads(auditor, "audit").size() == 2);
            // Opened twice, recorded once: a page reads the task again when something changes.
            assertThat(reads(auditor, id)).extracting(e -> e.by() + " " + e.action() + " " + e.outcome())
                    .containsExactlyInAnyOrder("vic VIEW_TASK DONE", "finn VIEW_TASK REFUSED");
            assertThat(reads(auditor, id)).filteredOn(e -> e.by().equals("vic")).singleElement()
                    .satisfies(e -> assertThat(e.detail()).isEqualTo("subject cust-44"));
            assertThat(reads(auditor, "audit")).extracting(e -> e.by() + " " + e.action() + " " + e.outcome())
                    .containsExactlyInAnyOrder("vic EXPORT_AUDIT DONE", "zed EXPORT_AUDIT REFUSED");
        } finally {
            Governance.of(runtime).decide(auditor, id, com.provenmap.kin.approval.Decision.Kind.REJECT, "test over", null)
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            waitUntil(() -> pending("/read-1").isEmpty());
        }
    }

    static List<com.provenmap.kin.governance.AuditEntry> reads(Principal who, String target) {
        return Governance.of(runtime).audit(who, AuditQuery.lastDays(1)).toCompletableFuture().join().stream()
                .filter(e -> target.equals(e.target()) && (e.action().equals("VIEW_TASK") || e.action().equals("EXPORT_AUDIT"))).toList();
    }

    @Test
    void aRoleTakenAwayStopsWorkingInAnOpenSession() throws Exception {
        var roles = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletionStage<java.util.Optional<Principal>>>();
        Principal max = Principal.of("max", RoleGrant.of(ConsoleRole.OPERATOR));
        ConsoleAuth auth = new ConsoleAuth() {
            @Override
            public Kind kind() {
                return Kind.PASSWORD;
            }

            @Override
            public java.util.concurrent.CompletionStage<java.util.Optional<Principal>> signIn(String user, String password) {
                return java.util.concurrent.CompletableFuture.completedFuture(java.util.Optional.of(max));
            }

            @Override
            public java.util.concurrent.CompletionStage<java.util.Optional<Principal>> current(Principal signedIn) {
                return roles.get();
            }
        };
        roles.set(java.util.concurrent.CompletableFuture.completedFuture(java.util.Optional.of(max)));
        ServerBinding other = Console.builder(runtime, auth).options(Console.Options.local(0)).start()
                .toCompletableFuture().get(10, TimeUnit.SECONDS);
        try {
            String at = "http://127.0.0.1:" + other.localAddress().getPort() + "/api/v1/";
            HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
            http.send(HttpRequest.newBuilder(URI.create(at + "auth/login")).POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            HttpRequest me = HttpRequest.newBuilder(URI.create(at + "me")).build();
            JsonNode first = Json.parse(http.send(me, HttpResponse.BodyHandlers.ofString()).body());
            assertThat(first.path("can").path("operate").asBoolean()).isTrue();

            // Down to viewer, in the same session. The lookup cannot make them someone else.
            roles.set(java.util.concurrent.CompletableFuture.completedFuture(java.util.Optional.of(
                    Principal.of("someone", RoleGrant.of(ConsoleRole.VIEWER)))));
            JsonNode second = Json.parse(http.send(me, HttpResponse.BodyHandlers.ofString()).body());
            assertThat(second.path("can").path("operate").asBoolean()).isFalse();
            assertThat(second.path("id").asText()).isEqualTo("max");
            HttpRequest pause = HttpRequest.newBuilder(URI.create(at + "agents/refunder/pause"))
                    .header("X-CSRF-Token", first.path("csrf").asText()).POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            assertThat(http.send(pause, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

            // No role any more, and a lookup that fails.
            roles.set(java.util.concurrent.CompletableFuture.completedFuture(java.util.Optional.empty()));
            assertThat(http.send(me, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
            roles.set(java.util.concurrent.CompletableFuture.failedFuture(new java.io.IOException("directory down")));
            assertThat(http.send(me, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(503);
        } finally {
            other.unbind().toCompletableFuture().join();
        }
    }

    @Test
    void someoneScopedToAWorkflowUsesItsPagesAndSeesNoOther() throws Exception {
        Principal ana = Principal.of("ana", RoleGrant.of(ConsoleRole.ADMIN));
        String mine = "{\"schemaVersion\":\"1\",\"id\":\"s-mine\",\"start\":\"review\",\"nodes\":[{\"id\":\"review\",\"type\":\"human\","
                + "\"role\":\"ops\",\"title\":\"Check it\",\"next\":\"done\"},{\"id\":\"done\",\"type\":\"end\"}]}";
        String other = mine.replace("s-mine", "s-other");
        for (String spec : List.of(mine, other)) {
            assertThat(Governance.of(runtime).publishWorkflow(ana, Json.parse(spec), "test").toCompletableFuture()
                    .get(5, TimeUnit.SECONDS).done()).isTrue();
        }
        runtime.workflows().start("s-mine", "sm-1", Json.object(), com.provenmap.kin.workflow.StartOptions.defaults())
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        runtime.workflows().start("s-other", "so-1", Json.object(), com.provenmap.kin.workflow.StartOptions.defaults())
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        // An instance the console first hears of when it ends: its workflow is not known.
        runtime.services().activity.publish("workflow", "sx-1", "WorkflowCancelled", Json.object());
        User vic = new User().signIn("vic", "pw-v");
        waitUntil(() -> {
            try {
                String all = vic.json("api/v1/instances?q=s").toString();
                return all.contains("sm-1") && all.contains("so-1") && all.contains("sx-1")
                        && vic.json("api/v1/instances/sm-1").path("tasks").size() == 1;
            } catch (Exception e) {
                return false;
            }
        });

        try {
            User wes = new User().signIn("wes", "pw-w");
            JsonNode list = wes.json("api/v1/workflows");
            assertThat(list.path("workflows").findValuesAsText("id")).containsExactly("s-mine");
            assertThat(list.path("mayPublish").asBoolean()).isFalse();
            JsonNode instances = wes.json("api/v1/instances");
            assertThat(instances.path("instances").findValuesAsText("id")).containsExactly("sm-1");
            assertThat(instances.path("total").asInt()).isEqualTo(1);
            assertThat(instances.path("workflows").toString()).isEqualTo("[\"s-mine\"]");
            assertThat(wes.json("api/v1/instances?workflow=s-other").path("total").asInt()).isZero();
            JsonNode inst = wes.json("api/v1/instances/sm-1");
            assertThat(inst.path("status").path("workflowId").asText()).isEqualTo("s-mine");
            assertThat(inst.path("tasks").size()).isEqualTo(1);
            assertThat(inst.path("may").path("cancel").asBoolean()).isFalse();
            // Another workflow's instance and one that does not exist get the same answer.
            assertThat(wes.get("api/v1/instances/so-1").statusCode()).isEqualTo(403);
            assertThat(wes.get("api/v1/instances/nope").statusCode()).isEqualTo(403);
            // A viewer does not edit, and the participants page is for people who may see everything.
            assertThat(wes.get("api/v1/workflow-parts").statusCode()).isEqualTo(403);
            assertThat(wes.post("api/v1/workflows/validate", "{\"spec\":" + mine + "}").statusCode()).isEqualTo(403);
            assertThat(wes.get("api/v1/participants").statusCode()).isEqualTo(403);

            // A scope on an agent reaches no workflow.
            User rae = new User().signIn("rae", "pw-r");
            assertThat(rae.json("api/v1/workflows").path("workflows").size()).isZero();
            assertThat(rae.json("api/v1/instances").path("total").asInt()).isZero();
            assertThat(rae.json("api/v1/instances").path("workflows").size()).isZero();

            // The workflow's publisher gets what the editor needs, for that workflow only.
            User wyn = new User().signIn("wyn", "pw-y");
            assertThat(wyn.json("api/v1/workflows").path("mayPublish").asBoolean()).isTrue();
            JsonNode parts = wyn.json("api/v1/workflow-parts");
            assertThat(parts.path("agents").findValuesAsText("name")).contains("refunder");
            HttpResponse<String> checked = wyn.post("api/v1/workflows/validate", "{\"spec\":" + mine + "}");
            assertThat(checked.statusCode()).as(checked.body()).isEqualTo(200);
            assertThat(Json.parse(checked.body()).path("valid").asBoolean()).isTrue();
            assertThat(wyn.post("api/v1/workflows/validate", "{\"spec\":" + other + "}").statusCode()).isEqualTo(403);
            HttpResponse<String> published = wyn.post("api/v1/workflows/publish", "{\"spec\":" + mine + ",\"reason\":\"again\"}");
            assertThat(Json.parse(published.body()).path("done").asBoolean()).as(published.body()).isTrue();

            // The workflow's operator may cancel. Tasks are scoped by role, so the page offers no Reassign.
            User oda = new User().signIn("oda", "pw-d");
            JsonNode may = oda.json("api/v1/instances/sm-1").path("may");
            assertThat(may.path("cancel").asBoolean()).isTrue();
            assertThat(may.path("reassign").asBoolean()).isFalse();
            assertThat(new User().signIn("olu", "pw-o").json("api/v1/instances/sm-1").path("may").path("reassign").asBoolean()).isTrue();
            assertThat(oda.post("api/v1/instances/so-1/cancel", "{\"reason\":\"x\"}").statusCode()).isEqualTo(403);
            HttpResponse<String> cancelled = oda.post("api/v1/instances/sm-1/cancel", "{\"reason\":\"test over\"}");
            assertThat(Json.parse(cancelled.body()).path("done").asBoolean()).as(cancelled.body()).isTrue();
        } finally {
            for (String id : List.of("sm-1", "so-1")) {
                runtime.workflows().cancel(id, "ana", "test over").toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
            waitUntil(() -> runtime.tasks().pending(null).toCompletableFuture().join().stream().map(t -> t.task().taskId())
                    .noneMatch(t -> ConsoleOps.ofInstance(t, "sm-1") || ConsoleOps.ofInstance(t, "so-1")));
        }
    }

    @Test
    void peopleAndRobotsAreShownOnHomeAndInSearchOnlyToARoleWithoutAScope() throws Exception {
        Principal ana = Principal.of("ana", RoleGrant.of(ConsoleRole.ADMIN));
        var person = com.provenmap.kin.participant.ParticipantId.person("p-77");
        String spec = "{\"schemaVersion\":\"1\",\"id\":\"s-people\",\"start\":\"review\",\"nodes\":[{\"id\":\"review\",\"type\":\"human\","
                + "\"role\":\"ops\",\"title\":\"Check it\",\"next\":\"done\"},{\"id\":\"done\",\"type\":\"end\"}]}";
        assertThat(Governance.of(runtime).publishWorkflow(ana, Json.parse(spec), "test").toCompletableFuture()
                .get(5, TimeUnit.SECONDS).done()).isTrue();
        runtime.workflows().start("s-people", "sp-1", Json.object(), com.provenmap.kin.workflow.StartOptions.defaults())
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        try {
            waitUntil(() -> taskOf("sp-1") != null);
            assertThat(Governance.of(runtime).reassignTask(ana, taskOf("sp-1"), null, person, "test").toCompletableFuture()
                    .get(5, TimeUnit.SECONDS).done()).isTrue();
            runtime.directory().setPresence(person, com.provenmap.kin.participant.Presence.State.AWAY);
            fleet.goOffline("cart-1");

            // Someone who may see everything gets both, which also shows there is something to hide.
            User vic = new User().signIn("vic", "pw-v");
            waitUntil(() -> {
                try {
                    JsonNode home = vic.json("api/v1/home");
                    return home.path("people").toString().contains("Test Person") && home.path("robots").toString().contains("cart-1");
                } catch (Exception e) {
                    return false;
                }
            });
            assertThat(vic.json("api/v1/search?q=test%20person").toString()).contains("Test Person").contains("person:p-77");
            assertThat(vic.json("api/v1/search?q=cart").toString()).contains("robot:cart-1");

            // A scope on an agent, a workflow or a task role covers neither; zed has no role at all.
            for (String[] who : new String[][]{{"rae", "pw-r"}, {"wes", "pw-w"}, {"finn", "pw-f"}, {"zed", "pw-z"}}) {
                User u = new User().signIn(who[0], who[1]);
                JsonNode home = u.json("api/v1/home");
                assertThat(home.path("people").isArray() && home.path("people").isEmpty()).as(who[0]).isTrue();
                assertThat(home.path("robots").isArray() && home.path("robots").isEmpty()).as(who[0]).isTrue();
                for (String q : List.of("test%20person", "p-77", "person", "cart", "robot")) {
                    assertThat(u.json("api/v1/search?q=" + q).toString()).as(who[0] + " " + q)
                            .doesNotContain("Test Person").doesNotContain("p-77").doesNotContain("cart-1");
                }
            }
            assertThat(new User().signIn("rae", "pw-r").json("api/v1/search?q=refund").toString()).contains("refunder");
        } finally {
            fleet.comeOnline("cart-1");
            runtime.workflows().cancel("sp-1", "ana", "test over").toCompletableFuture().get(5, TimeUnit.SECONDS);
            waitUntil(() -> taskOf("sp-1") == null);
        }
    }

    /** The open task of a workflow instance, or null. */
    static String taskOf(String instanceId) {
        return runtime.tasks().pending(null).toCompletableFuture().join().stream().map(t -> t.task().taskId())
                .filter(t -> ConsoleOps.ofInstance(t, instanceId)).findFirst().orElse(null);
    }

    @Test
    void theLiveFeedSaysWhichPagesChangedAndNamesNothing() throws Exception {
        assertThat(new User().get("api/v1/stream").statusCode()).isEqualTo(401);
        User rae = new User().signIn("rae", "pw-r");
        HttpResponse<java.io.InputStream> feed = rae.http.sendAsync(HttpRequest.newBuilder(URI.create(base + "api/v1/stream")).build(),
                HttpResponse.BodyHandlers.ofInputStream()).get(10, TimeUnit.SECONDS);
        assertThat(feed.statusCode()).isEqualTo(200);
        List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        Thread reader = Thread.ofVirtual().start(() -> {
            try (var in = new java.io.BufferedReader(new java.io.InputStreamReader(feed.body(), StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null; ) {
                    if (line.startsWith("data:") && line.length() > 5) events.add(line.substring(5));
                }
            } catch (java.io.IOException e) {
                // The test closed the feed.
            }
        });
        try {
            var activity = runtime.services().activity;
            waitUntil(() -> {
                // Again each time: the feed may not be listening yet when its response starts.
                activity.publish("workflow", "secret-order-7", "WorkflowStarted", Json.object().put("workflowId", "secret-flow"));
                activity.publish("workflow", "secret-order-7", "WorkflowCancelled", Json.object());
                activity.publish("session", "another|secret-customer-7", "TurnCompleted", Json.object());
                activity.publish("participant", "person:secret-7", "PresenceChanged", Json.object());
                String all = String.join("", events);
                return all.contains("\"workflows\"") && all.contains("\"agents\"") && all.contains("\"participants\"");
            });
            for (String event : events) {
                for (JsonNode change : Json.parse(event)) {
                    assertThat(change.properties()).extracting(Map.Entry::getKey).as(event).containsExactly("topic");
                }
            }
            assertThat(String.join("", events)).doesNotContain("secret").doesNotContain("another");
        } finally {
            feed.body().close();
            reader.join(5_000);
        }
    }

    @Test
    void aChangeThatGivesMoreRoomWaitsForASecondPersonAndAChangeCanBeScheduled() throws Exception {
        User pia = new User().signIn("pia", "pw-p");
        User pat = new User().signIn("pat", "pw-t");
        User vic = new User().signIn("vic", "pw-v");
        String toFull = "{\"changes\":[{\"change\":\"autonomy\",\"agentType\":\"refunder\",\"level\":\"FULL\"}]";
        try {
            // Applying it straight away is refused: it gives the agent more room.
            JsonNode direct = Json.parse(pia.post("api/v1/policy/change", toFull + ",\"reason\":\"x\"}").body());
            assertThat(direct.path("done").asBoolean()).isFalse();
            assertThat(direct.path("needsReview").asBoolean()).isTrue();
            assertThat(vic.post("api/v1/policy/propose", toFull + ",\"reason\":\"x\"}").statusCode()).isEqualTo(403);

            HttpResponse<String> proposed = pia.post("api/v1/policy/propose", toFull + ",\"reason\":\"Refunds look right for a month\"}");
            JsonNode prop = Json.parse(proposed.body()).path("after");
            assertThat(prop.path("status").asText()).as(proposed.body()).isEqualTo("WAITING_REVIEW");
            String id = prop.path("id").asText();
            assertThat(autonomy()).isEqualTo("LIMITED");
            assertThat(notices).anyMatch(n -> n.id().equals(id) && n.link().endsWith(id));

            // The proposer cannot review it; the second admin sees it on the home page.
            assertThat(pia.json("api/v1/home").path("reviews").toString()).doesNotContain(id);
            assertThat(pat.json("api/v1/home").path("reviews").toString()).contains(id).contains("FULL");
            JsonNode self = Json.parse(pia.post("api/v1/policy/proposals/" + id + "/review", "{\"approve\":true}").body());
            assertThat(self.path("done").asBoolean()).isFalse();
            assertThat(self.path("message").asText()).contains("second person");
            assertThat(pat.post("api/v1/policy/proposals/" + id + "/review", "{\"approve\":false}").statusCode()).isEqualTo(400);
            HttpResponse<String> approved = pat.post("api/v1/policy/proposals/" + id + "/review", "{\"approve\":true,\"note\":\"Agreed\"}");
            assertThat(Json.parse(approved.body()).path("done").asBoolean()).as(approved.body()).isTrue();
            waitUntil(() -> autonomy().equals("FULL"));
            JsonNode newest = vic.json("api/v1/policy/history").path("versions").get(0);
            assertThat(newest.path("by").asText()).isEqualTo("pia");
            assertThat(newest.path("reason").asText()).contains("reviewed by pat");

            // A withdrawn proposal never applies.
            String back = "{\"changes\":[{\"change\":\"autonomy\",\"agentType\":\"refunder\",\"level\":\"LIMITED\"}]";
            String another = Json.parse(pia.post("api/v1/policy/propose", toFull.replace("FULL", "LIMITED")
                    + ",\"reason\":\"Back to limited\",\"applyAt\":\"" + java.time.Instant.now().plusSeconds(3600) + "\"}").body())
                    .path("after").path("id").asText();
            assertThat(pia.json("api/v1/policy/proposals").path("proposals").get(0).path("status").asText()).isEqualTo("SCHEDULED");
            assertThat(Json.parse(pia.post("api/v1/policy/proposals/" + another + "/withdraw", "{}").body()).path("done").asBoolean()).isTrue();

            // A tightening change scheduled two seconds ahead applies by itself, without review.
            HttpResponse<String> scheduled = pia.post("api/v1/policy/propose", back + ",\"reason\":\"End of the trial\",\"applyAt\":\""
                    + java.time.Instant.now().plusSeconds(2) + "\"}");
            assertThat(Json.parse(scheduled.body()).path("after").path("status").asText()).as(scheduled.body()).isEqualTo("SCHEDULED");
            assertThat(autonomy()).isEqualTo("FULL");
            waitUntil(() -> autonomy().equals("LIMITED"));
            JsonNode list = pia.json("api/v1/policy/proposals").path("proposals");
            assertThat(list.toString()).contains("WITHDRAWN").contains("APPLIED");
        } finally {
            if (!autonomy().equals("LIMITED")) {
                Governance.of(runtime).changePolicy(Principal.of("ana", RoleGrant.of(ConsoleRole.ADMIN)),
                        List.of(new com.provenmap.kin.governance.PolicyChange.SetAutonomy("refunder", null)), -1, "Test over")
                        .toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
        }
    }
}
