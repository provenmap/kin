package io.durableagents.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.typesafe.config.ConfigFactory;
import io.durableagents.DurableAgents;
import io.durableagents.agent.AgentDefinition;
import io.durableagents.agent.AskOptions;
import io.durableagents.approval.ApprovalPolicy;
import io.durableagents.approval.ApprovalRule;
import io.durableagents.console.ConsoleAuth.DevUser;
import io.durableagents.governance.AuditQuery;
import io.durableagents.governance.ConsoleRole;
import io.durableagents.governance.Principal;
import io.durableagents.governance.RoleGrant;
import io.durableagents.governance.Scope;
import io.durableagents.json.Json;
import io.durableagents.model.ScriptedModelGateway;
import io.durableagents.tool.AgentTool;
import io.durableagents.tool.ToolRegistry;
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

import static io.durableagents.model.ScriptedModelGateway.callTool;
import static io.durableagents.model.ScriptedModelGateway.hasToolResult;
import static io.durableagents.model.ScriptedModelGateway.lastUserText;
import static io.durableagents.model.ScriptedModelGateway.reply;
import static org.assertj.core.api.Assertions.assertThat;

class ConsoleTest {

    static ActorTestKit kit;
    static DurableAgents runtime;
    static ServerBinding binding;
    static String base;
    static final AtomicInteger refunds = new AtomicInteger();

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
                durable-agents.query-plugin-id = "pekko.persistence.testkit.query"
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
        runtime = DurableAgents.builder(kit.system())
                .modelGateway(model)
                .tools(new ToolRegistry().registerAnnotated(new Shop()))
                .approvalPolicy(new ApprovalPolicy() {
                    @Override
                    public JsonNode limits(String agentType) {
                        return Json.object().put("refundLimit", 50);
                    }
                })
                .agent(AgentDefinition.builder("refunder", "1").prompt("refund", "1", "Refund orders.").model("m")
                        .tool("issue_refund", ApprovalRule.above("args.amount > limits.refundLimit", "finance")).build())
                .start();
        binding = Console.builder(runtime, ConsoleAuth.devUsers(
                        DevUser.of("ana", "pw-a", RoleGrant.of(ConsoleRole.ADMIN)),
                        DevUser.of("finn", "pw-f", RoleGrant.of(ConsoleRole.APPROVER, Scope.role("finance").upTo("500"))),
                        DevUser.of("sam", "pw-s", RoleGrant.of(ConsoleRole.APPROVER, Scope.role("ops"))),
                        DevUser.of("vic", "pw-v", RoleGrant.of(ConsoleRole.VIEWER))))
                .options(Console.Options.local(0).withTitle("Test console"))
                .start().toCompletableFuture().get(10, TimeUnit.SECONDS);
        base = "http://127.0.0.1:" + binding.localAddress().getPort() + "/";
    }

    @AfterAll
    static void stop() {
        binding.unbind().toCompletableFuture().join();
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
        assertThat(mine.toString()).contains("amount 120").contains("amount 80\"").doesNotContain("amount 700");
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
        waitUntil(() -> refunds.get() == 2);
        HttpResponse<String> rejected = ana.post("api/v1/approvals/" + enc(big) + "/decide",
                "{\"decision\":\"REJECT\",\"note\":\"Above what we refund without a return\"}");
        assertThat(Json.parse(rejected.body()).path("done").asBoolean()).as(rejected.body()).isTrue();
        assertThat(refunds.get()).isEqualTo(2);

        // Every decision is in the audit log with who made it; refusals too.
        Principal auditor = Principal.of("auditor", RoleGrant.of(ConsoleRole.ADMIN));
        waitUntil(() -> runtime.governance().audit(auditor, AuditQuery.lastDays(1)).toCompletableFuture().join().stream()
                .filter(e -> e.action().equals("DECIDE_TASK")).count() >= 4);
        var entries = runtime.governance().audit(auditor, AuditQuery.lastDays(1)).toCompletableFuture().join();
        assertThat(entries).anyMatch(e -> e.by().equals("finn") && e.action().equals("DECIDE_TASK") && e.outcome().equals("DONE"));
        assertThat(entries).anyMatch(e -> e.by().equals("sam") && e.outcome().equals("REFUSED"));
        assertThat(entries).anyMatch(e -> e.by().equals("ana") && e.reason().contains("Above what we refund"));

        JsonNode home = ana.json("api/v1/home");
        assertThat(home.has("approvals")).isTrue();
        assertThat(ana.json("api/v1/search?q=refund").toString()).contains("\"kind\":\"agent\"").contains("refunder");
        assertThat(ana.post("api/v1/auth/logout", "{}").statusCode()).isEqualTo(200);
    }
}
