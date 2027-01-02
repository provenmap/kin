package com.provenmap.kin.console.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.Kin;
import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.agent.AskOptions;
import com.provenmap.kin.approval.ApprovalPolicy;
import com.provenmap.kin.approval.ApprovalRule;
import com.provenmap.kin.console.Console;
import com.provenmap.kin.console.ConsoleAuth;
import com.provenmap.kin.console.ConsoleAuth.DevUser;
import com.provenmap.kin.console.mcp.ConsoleMcp.Group;
import com.provenmap.kin.governance.AuditEntry;
import com.provenmap.kin.governance.AuditQuery;
import com.provenmap.kin.governance.Autonomy;
import com.provenmap.kin.governance.ConsoleRole;
import com.provenmap.kin.governance.Governance;
import com.provenmap.kin.governance.PolicyChange;
import com.provenmap.kin.governance.Principal;
import com.provenmap.kin.governance.RoleGrant;
import com.provenmap.kin.governance.Scope;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.mcp.HttpMcpTransport;
import com.provenmap.kin.mcp.McpClient;
import com.provenmap.kin.mcp.McpException;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.tool.AgentTool;
import com.provenmap.kin.tool.ToolRegistry;
import com.typesafe.config.ConfigFactory;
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

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static com.provenmap.kin.model.ScriptedModelGateway.callTool;
import static com.provenmap.kin.model.ScriptedModelGateway.hasToolResult;
import static com.provenmap.kin.model.ScriptedModelGateway.lastUserText;
import static com.provenmap.kin.model.ScriptedModelGateway.reply;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConsoleMcpTest {

    static ActorTestKit kit;
    static Kin runtime;
    static Governance gov;
    static ServerBinding defaults;
    static ServerBinding deciding;
    static final AtomicInteger refunds = new AtomicInteger();

    static final Principal ANA = Principal.of("ana", RoleGrant.of(ConsoleRole.ADMIN));
    static final Principal VIC = Principal.of("vic", RoleGrant.of(ConsoleRole.VIEWER));
    static final Principal OLU = Principal.of("olu", RoleGrant.of(ConsoleRole.OPERATOR));
    static final Principal OTTO = Principal.of("otto", RoleGrant.of(ConsoleRole.OPERATOR, Scope.agent("packer")));
    static final Principal PIA = Principal.of("pia", RoleGrant.of(ConsoleRole.POLICY_ADMIN));
    static final Principal PAT = Principal.of("pat", RoleGrant.of(ConsoleRole.POLICY_ADMIN));
    static final Principal RUE = Principal.of("rue", RoleGrant.of(ConsoleRole.POLICY_ADMIN, Scope.agent("refunder")));
    static final Principal FINN = Principal.of("finn", RoleGrant.of(ConsoleRole.APPROVER, Scope.role("finance").upTo("500")));

    // Test-only tokens; a real application checks signed tokens in its authorizer.
    static final ConsoleMcpAuthorizer AUTH = token -> {
        for (Principal p : List.of(ANA, VIC, OLU, OTTO, PIA, PAT, RUE, FINN)) {
            if ((p.id() + "-token").equals(token)) return Optional.of(p);
        }
        return Optional.empty();
    };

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
        gov = Governance.of(runtime);
        Console console = Console.builder(runtime, ConsoleAuth.devUsers(DevUser.of("ana", "pw-a", RoleGrant.of(ConsoleRole.ADMIN))))
                .options(Console.Options.local(0)).build();
        defaults = ConsoleMcp.builder(runtime, console).build().endpoint(AUTH)
                .bind(kit.system(), "127.0.0.1", 0).toCompletableFuture().join();
        deciding = ConsoleMcp.builder(runtime, console).enable(Group.DECIDE_TASKS).payloads(true).build().endpoint(AUTH)
                .bind(kit.system(), "127.0.0.1", 0).toCompletableFuture().join();
    }

    @AfterAll
    static void stop() {
        defaults.unbind().toCompletableFuture().join();
        deciding.unbind().toCompletableFuture().join();
        kit.shutdownTestKit();
    }

    static McpClient client(ServerBinding server, Principal who) {
        URI endpoint = URI.create("http://127.0.0.1:" + server.localAddress().getPort() + "/mcp");
        return new McpClient(new HttpMcpTransport(endpoint, () -> who.id() + "-token", Duration.ofSeconds(10)))
                .connect().toCompletableFuture().join();
    }

    static List<String> tools(McpClient c) {
        return c.listTools().toCompletableFuture().join().stream().map(McpClient.RemoteTool::name).toList();
    }

    static JsonNode call(McpClient c, String tool, JsonNode args) {
        return c.callTool(tool, args, null).toCompletableFuture().join();
    }

    /** The answer of a call that worked. */
    static JsonNode ok(McpClient c, String tool, JsonNode args) {
        JsonNode r = call(c, tool, args);
        assertThat(r.path("isError").asBoolean()).as(tool + ": " + r).isFalse();
        return r.path("structuredContent");
    }

    /** The message of a call the tool refused. */
    static String refused(McpClient c, String tool, JsonNode args) {
        JsonNode r = call(c, tool, args);
        assertThat(r.path("isError").asBoolean()).as(tool + ": " + r).isTrue();
        return r.path("content").path(0).path("text").asText();
    }

    static void waitUntil(BooleanSupplier ok) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!ok.getAsBoolean() && System.currentTimeMillis() < deadline) Thread.sleep(50);
        assertThat(ok.getAsBoolean()).isTrue();
    }

    static List<AuditEntry> audit(String by, String action) {
        return gov.audit(ANA, AuditQuery.lastDays(1).by(by).action(action)).toCompletableFuture().join();
    }

    @Test
    void aCallerIsOfferedTheToolsOfTheGroupsThatAreOnAndThatTheirRoleCouldUse() {
        List<String> viewer = tools(client(defaults, VIC));
        assertThat(viewer).contains("whoami", "get_home", "list_approvals", "get_policy", "search_audit")
                .doesNotContain("pause_agent", "propose_policy_change", "decide_task", "preview_erasure");

        List<String> operator = tools(client(defaults, OLU));
        assertThat(operator).containsAll(viewer).contains("pause_agent", "resume_agent", "retry_step", "run_trigger_now")
                .doesNotContain("propose_policy_change", "cancel_workflow", "skip_step", "reassign_task", "rollback_agent");

        // An admin holds every role, and still gets only the groups that are on.
        List<String> admin = tools(client(defaults, ANA));
        assertThat(admin).containsAll(operator).contains("propose_policy_change", "withdraw_policy_proposal")
                .doesNotContain("decide_task", "claim_task", "cancel_turn", "change_policy", "revert_policy",
                        "review_policy_proposal", "set_rollout", "publish_workflow", "erase_subject");
        assertThat(tools(client(deciding, FINN))).contains("decide_task", "claim_task", "decline_task")
                .doesNotContain("reassign_task", "pause_agent");

        // A tool that is off answers as one that does not exist.
        assertThatThrownBy(() -> call(client(defaults, ANA), "erase_subject",
                Json.object().put("subjectId", "s").put("confirmation", "s").put("reason", "asked")))
                .isInstanceOf(CompletionException.class).cause().hasMessageContaining("Unknown tool");
        assertThatThrownBy(() -> client(defaults, Principal.of("nobody")))
                .isInstanceOf(CompletionException.class)
                .cause().isInstanceOfSatisfying(McpException.class, e -> assertThat(e.code()).isEqualTo(401));

        JsonNode me = ok(client(defaults, OLU), "whoami", Json.object());
        assertThat(me.path("id").asText()).isEqualTo("olu");
        assertThat(me.path("via").asText()).isEqualTo("mcp");
        assertThat(me.path("payloads").asBoolean()).isFalse();
        assertThat(me.path("grants").toString()).contains("OPERATOR");
    }

    @Test
    void anActionIsCheckedAndAuditedAsThePrincipalWithViaMcp() throws Exception {
        McpClient olu = client(defaults, OLU);
        JsonNode paused = ok(olu, "pause_agent", Json.object().put("agentType", "refunder").put("reason", "spike in refunds"));
        assertThat(paused.path("done").asBoolean()).isTrue();
        assertThat(paused.path("message").asText()).isEqualTo("refunder is paused");
        assertThat(ok(olu, "list_agents", Json.object()).toString()).contains("refunder");
        waitUntil(() -> !audit("olu", "PAUSE_AGENT").isEmpty());
        AuditEntry entry = audit("olu", "PAUSE_AGENT").get(0);
        assertThat(entry.via()).isEqualTo("mcp");
        assertThat(entry.outcome()).isEqualTo("DONE");
        assertThat(entry.reason()).isEqualTo("spike in refunds");
        assertThat(ok(olu, "search_audit", Json.object().put("action", "PAUSE_AGENT")).path("entries").get(0)
                .path("via").asText()).isEqualTo("mcp");
        assertThat(ok(olu, "resume_agent", Json.object().put("agentType", "refunder")).path("done").asBoolean()).isTrue();

        // Otto operates another agent type: the tool is offered, and governance refuses this target and records it.
        McpClient otto = client(defaults, OTTO);
        assertThat(refused(otto, "pause_agent", Json.object().put("agentType", "refunder")))
                .contains("otto may not pause agent agent refunder");
        waitUntil(() -> !audit("otto", "PAUSE_AGENT").isEmpty());
        assertThat(audit("otto", "PAUSE_AGENT").get(0).outcome()).isEqualTo("REFUSED");
        assertThat(audit("otto", "PAUSE_AGENT").get(0).via()).isEqualTo("mcp");

        // What the caller got wrong comes back in words.
        assertThat(refused(olu, "retry_step", Json.object().put("instanceId", "i-1").put("stepKey", "s")))
                .contains("Invalid arguments");
        assertThat(refused(olu, "get_instance", Json.object().put("instanceId", "no-such-instance")))
                .contains("No workflow instance no-such-instance");
    }

    @Test
    void aProposedPolicyChangeWaitsForASecondPerson() {
        McpClient pia = client(defaults, PIA);
        long version = ok(pia, "get_policy", Json.object()).path("version").asLong();
        Autonomy before = gov.policyInForce().autonomyOf("refunder");
        JsonNode args = Json.object().put("reason", "the refunder has been right for a month");
        // Tightening needs no second review in the console; through MCP every proposal waits for one.
        ((com.fasterxml.jackson.databind.node.ObjectNode) args).putArray("changes").addObject()
                .put("change", "autonomy").put("agentType", "refunder").put("level", "SUGGEST");
        assertThat(ok(pia, "preview_policy_change", args).path("diff").toString()).contains("refunder");
        JsonNode proposed = ok(pia, "propose_policy_change", args);
        assertThat(proposed.path("done").asBoolean()).as(proposed.toString()).isTrue();
        String id = proposed.path("after").path("id").asText();
        assertThat(proposed.path("after").path("status").asText()).isEqualTo("WAITING_REVIEW");
        assertThat(gov.policyInForce().version()).isEqualTo(version);
        assertThat(gov.policyInForce().autonomyOf("refunder")).isEqualTo(before);
        assertThat(ok(pia, "list_policy_proposals", Json.object()).toString()).contains(id);

        // The proposer cannot approve it, and the tool to review is not offered at all.
        assertThat(tools(pia)).doesNotContain("review_policy_proposal");
        assertThat(gov.reviewProposal(PIA, id, true, null).toCompletableFuture().join().done()).isFalse();
        assertThat(gov.policyInForce().autonomyOf("refunder")).isEqualTo(before);

        // Pia withdraws her own proposal, and cannot withdraw Pat's.
        assertThat(ok(pia, "withdraw_policy_proposal", Json.object().put("proposalId", id)).path("done").asBoolean()).isTrue();
        String pats = gov.proposePolicy(PAT, List.of(new PolicyChange.SetAutonomy("refunder", Autonomy.SUGGEST)), -1,
                "a test", null, true).toCompletableFuture().join().after().path("id").asText();
        assertThat(refused(pia, "withdraw_policy_proposal", Json.object().put("proposalId", pats)))
                .contains("was made by pat");
        gov.withdrawProposal(PAT, pats, "done testing").toCompletableFuture().join();

        // Rue administers only the refunder, which is enough to open it, propose a change to it and take that back.
        McpClient rue = client(defaults, RUE);
        assertThat(ok(rue, "get_agent", Json.object().put("agentType", "refunder")).path("type").asText()).isEqualTo("refunder");
        String rues = ok(rue, "propose_policy_change", args).path("after").path("id").asText();
        assertThat(ok(rue, "list_policy_proposals", Json.object()).toString()).contains(rues);
        assertThat(ok(rue, "withdraw_policy_proposal", Json.object().put("proposalId", rues)).path("done").asBoolean()).isTrue();
        assertThat(gov.policyInForce().version()).isEqualTo(version);
    }

    @Test
    void payloadsAreLeftOutAndDecidingIsOffUntilTheApplicationTurnsThemOn() throws Exception {
        int before = refunds.get();
        runtime.agents().ask("refunder", "m-1", Json.text("refund R1 120"), AskOptions.defaults().timeout(Duration.ofMinutes(1)));
        McpClient ana = client(defaults, ANA);
        waitUntil(() -> ok(ana, "list_approvals", Json.object().put("view", "all")).path("items").size() == 1);
        JsonNode item = ok(ana, "list_approvals", Json.object().put("view", "all")).path("items").get(0);
        String taskId = item.path("id").asText();
        assertThat(item.path("tool").asText()).isEqualTo("issue_refund");
        assertThat(item.has("args")).isFalse();
        JsonNode closed = ok(ana, "get_approval", Json.object().put("taskId", taskId));
        assertThat(closed.path("payloadsShown").asBoolean()).isFalse();
        assertThat(closed.has("args")).isFalse();
        assertThat(closed.has("details")).isFalse();
        assertThat(ok(ana, "get_home", Json.object()).path("approvals").path("count").asInt()).isEqualTo(1);

        McpClient finn = client(deciding, FINN);
        JsonNode open = ok(finn, "get_approval", Json.object().put("taskId", taskId));
        assertThat(open.path("args").path("amount").asDouble()).isEqualTo(120);
        assertThat(open.path("may").path("decide").asBoolean()).isTrue();
        assertThat(refused(finn, "decide_task", Json.object().put("taskId", taskId).put("decision", "REJECT")))
                .contains("A rejection needs a reason");
        JsonNode decided = ok(finn, "decide_task", Json.object().put("taskId", taskId).put("decision", "APPROVE"));
        assertThat(decided.path("done").asBoolean()).as(decided.toString()).isTrue();
        waitUntil(() -> refunds.get() == before + 1);
        waitUntil(() -> !audit("finn", "DECIDE_TASK").isEmpty());
        assertThat(audit("finn", "DECIDE_TASK").get(0).via()).isEqualTo("mcp");

        // The audit log follows the same setting, and says who was shown the arguments.
        JsonNode decisions = Json.object().put("action", "DECIDE_TASK").put("by", "finn");
        JsonNode without = ok(ana, "search_audit", decisions).path("entries").get(0);
        assertThat(without.path("outcome").asText()).isEqualTo("DONE");
        assertThat(without.has("before")).isFalse();
        assertThat(ok(client(deciding, ANA), "search_audit", decisions).path("entries").get(0).path("before").has("task")).isTrue();
        assertThat(audit("finn", "VIEW_TASK")).singleElement().satisfies(e -> assertThat(e.via()).isEqualTo("mcp"));
        assertThat(audit("ana", "VIEW_TASK")).isEmpty();
    }
}
