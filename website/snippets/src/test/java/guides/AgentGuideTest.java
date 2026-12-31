package guides;

import com.provenmap.kin.Kin;
import com.provenmap.kin.agent.AgentCall;
import com.provenmap.kin.agent.AgentDefinition;
import com.provenmap.kin.agent.AskOptions;
import com.provenmap.kin.agent.Budget;
import com.provenmap.kin.agent.Guardrail;
import com.provenmap.kin.agent.MemoryPolicy;
import com.provenmap.kin.agent.RetryPolicy;
import com.provenmap.kin.agent.TurnResult;
import com.provenmap.kin.approval.ApprovalRule;
import com.provenmap.kin.approval.Decision;
import com.provenmap.kin.hook.HookDecision;
import com.provenmap.kin.hook.Hooks;
import com.provenmap.kin.inbox.PendingTask;
import com.provenmap.kin.json.Description;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.model.ModelRequest;
import com.provenmap.kin.model.ModelResponse;
import com.provenmap.kin.model.PriceTable;
import com.provenmap.kin.model.ScriptedModelGateway;
import com.provenmap.kin.replay.ReplayOptions;
import com.provenmap.kin.replay.ReplayReport;
import com.provenmap.kin.skill.AgentProfile;
import com.provenmap.kin.skill.Skill;
import com.provenmap.kin.skill.SkillFolder;
import com.provenmap.kin.skill.SkillRef;
import com.provenmap.kin.skill.SkillTestKit;
import com.provenmap.kin.tool.AgentTool;
import com.provenmap.kin.tool.ToolException;
import com.provenmap.kin.tool.ToolInvocation;
import com.provenmap.kin.tool.ToolRegistry;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.provenmap.kin.model.ScriptedModelGateway.callTool;
import static com.provenmap.kin.model.ScriptedModelGateway.hasToolResult;
import static com.provenmap.kin.model.ScriptedModelGateway.lastUserText;
import static com.provenmap.kin.model.ScriptedModelGateway.reply;
import static com.provenmap.kin.model.ScriptedModelGateway.toolResult;
import static org.assertj.core.api.Assertions.assertThat;

/** Snippets for the agent guides. Each one is shown on the site and run here. */
class AgentGuideTest {

    static final AtomicInteger refunds = new AtomicInteger();

    // docs:start:tools
    public static class ShopTools {

        @AgentTool(description = "Looks up an order: item, total and status", readOnly = true)
        public Map<String, Object> lookupOrder(@Description("Order id, such as R-1042") String orderId) {
            if (!orderId.startsWith("R-")) throw ToolException.rejected("Order ids start with R-");
            return Map.of("orderId", orderId, "total", 120, "status", "delivered");
        }

        @AgentTool(description = "Refunds an order", idempotent = true, scope = "refunds")
        public CompletionStage<Map<String, Object>> issueRefund(String orderId, double amount, ToolInvocation call) {
            return payments(call.idempotencyKey(), orderId, amount);
        }
    }
    // docs:end:tools

    static CompletionStage<Map<String, Object>> payments(String key, String orderId, double amount) {
        refunds.incrementAndGet();
        return CompletableFuture.completedFuture(Map.of("orderId", orderId, "refunded", amount));
    }

    // docs:start:scripted-model
    /** Asks for a refund of the number in the question, then reports the result. */
    static ModelResponse script(ModelRequest request) {
        if (!hasToolResult(request, "issue_refund")) {
            int amount = Integer.parseInt(lastUserText(request).replaceAll("\\D", ""));
            return callTool(request, "The customer asked for it.", "issue_refund",
                    Map.of("orderId", "R-1", "amount", amount));
        }
        return reply(request, "Result: " + toolResult(request, "issue_refund"));
    }
    // docs:end:scripted-model

    static ModelResponse model(ModelRequest request) {
        if (request.model().equals("asks-pricing")) {
            return hasToolResult(request, "ask_pricing") ? reply(request, "Pricing says: " + toolResult(request, "ask_pricing"))
                    : callTool(request, "Ask pricing.", "ask_pricing", Map.of("request", "Price of SKU-1?"));
        }
        if (request.model().equals("pricing")) return reply(request, "45");
        if (request.model().equals("text")) return reply(request, "Hello from the model");
        return script(request);
    }

    static ActorTestKit kit;
    static Kin runtime;

    @BeforeAll
    static void start() {
        kit = TestRuntime.kit();
        // docs:start:guardrail
        Guardrail noPromises = (agentType, output) -> output.path("text").asText().contains("guarantee")
                ? Guardrail.Result.reject("Do not guarantee anything; say what will happen next")
                : Guardrail.Result.pass();
        // docs:end:guardrail

        // docs:start:refund-agent
        AgentDefinition refundAgent = AgentDefinition.builder("refunds", "1")
                .systemPrompt("refunds", "1", "You handle refund requests.")
                .model("scripted")
                .tool("lookup_order")
                .tool("issue_refund", ApprovalRule.above("args.amount > 50", "finance")
                        .withTimeout(Duration.ofHours(4), "finance-leads"))
                .build();
        // docs:end:refund-agent

        // docs:start:limits
        AgentDefinition careful = AgentDefinition.builder("careful", "1")
                .systemPrompt("careful", "1", "You answer questions about orders.")
                .model("text", "scripted")                                  // primary, then fallback
                .budget(Budget.unlimited()
                        .perCall(4_000, null)
                        .perSession(20_000, "0.50")
                        .perDay(1_000_000, "25.00"))
                .memory(MemoryPolicy.summariseAfter(40, 10))
                .modelRetries(new RetryPolicy(3, Duration.ofSeconds(1), Duration.ofSeconds(8)))
                .maxModelCallsPerTurn(8)
                .guardrail(noPromises)
                .build();
        // docs:end:limits

        // docs:start:agent-call
        AgentDefinition support = AgentDefinition.builder("support", "1")
                .systemPrompt("support", "1", "You help customers. Ask pricing about prices.")
                .model("asks-pricing")
                .agent(AgentCall.to("pricing")
                        .timeout(Duration.ofMinutes(1))
                        .maxSpend("0.05"))
                .build();
        AgentDefinition pricing = AgentDefinition.builder("pricing", "1")
                .purpose("Knows the price of every product")
                .systemPrompt("pricing", "1", "You answer with a price.")
                .model("pricing")
                .build();
        // docs:end:agent-call

        // docs:start:skill
        Skill refundsSkill = Skill.builder("refunds", "1")
                .description("Issues refunds, asking finance above a limit")
                .instructions("Refunds up to {{settings.refundLimit}} go through at once; larger ones wait for finance.")
                .setting("refundLimit", "number", 50)
                .tool("issue_refund", ApprovalRule.above("args.amount > settings.refundLimit", "finance"))
                .build();

        AgentProfile returnsDesk = AgentProfile.builder("returns-desk", "1")
                .model("scripted", null)
                .hook(Hooks.beforeToolCall("no-refunds-over-500", (ctx, tool, args) ->
                        tool.equals("issue_refund") && args.path("amount").asDouble() > 500
                                ? HookDecision.deny("Refunds over 500 go through the returns manager")
                                : HookDecision.proceed()))
                .build();

        AgentDefinition desk = AgentDefinition.builder("desk", "1")
                .extend("returns-desk")
                .skill(SkillRef.of("refunds").setting("refundLimit", 80))
                .systemPrompt("desk", "1", "You work on the returns desk.")
                .build();
        // docs:end:skill

        runtime = Kin.builder(kit.system())
                .singleNode()
                .modelGateway(new ScriptedModelGateway(AgentGuideTest::model))
                .prices(PriceTable.free().price("text", "0.15", "0.60"))
                .tools(new ToolRegistry().registerAnnotated(new ShopTools()))
                .skill(refundsSkill)
                .profile(returnsDesk)
                .agent(refundAgent).agent(careful).agent(support).agent(pricing).agent(desk)
                .start();
    }

    @AfterAll
    static void stop() {
        kit.shutdownTestKit();
    }

    static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    // docs:start:approval-test
    @Test
    void aLargeRefundWaitsForFinance() throws Exception {
        CompletionStage<TurnResult> turn = runtime.agents().ask("refunds", "s-1", "Refund 120");

        PendingTask task = firstTask("finance");
        assertThat(task.details().path("args").path("amount").asInt()).isEqualTo(120);
        await(runtime.tasks().decide(task.task().taskId(), Decision.approve("maria")));

        assertThat(await(turn).text()).contains("120");
    }
    // docs:end:approval-test

    static PendingTask firstTask(String role) throws Exception {
        for (int i = 0; i < 100; i++) {
            List<PendingTask> open = await(runtime.tasks().pending(role));
            if (!open.isEmpty()) return open.get(0);
            Thread.sleep(50);
        }
        throw new AssertionError("No task for " + role);
    }

    @Test
    void askOptions() throws Exception {
        StringBuilder screen = new StringBuilder();
        String requestId = "req-1";
        // docs:start:ask-options
        CompletionStage<TurnResult> turn = runtime.agents().ask("careful", "customer-7", Json.text("Hello"),
                AskOptions.defaults()
                        .subject("customer-7")                 // payloads are erased by this id
                        .turnId(requestId)                     // repeating the request does not run it twice
                        .timeout(Duration.ofSeconds(30))       // how long this future waits, not the turn
                        .onToken(screen::append)
                        .onDiscardPartial(() -> screen.setLength(0)));
        // docs:end:ask-options
        assertThat(await(turn).text()).isEqualTo("Hello from the model");
    }

    @Test
    void agentsCallAgents() throws Exception {
        TurnResult r = await(runtime.agents().ask("support", "s-2", "How much is SKU-1?"));
        assertThat(r.text()).contains("45");
    }

    @Test
    void skillSettingsAndHooks() throws Exception {
        int before = refunds.get();
        assertThat(await(runtime.agents().ask("desk", "d-1", "Refund 70")).text()).contains("70");
        assertThat(refunds.get()).isEqualTo(before + 1);
        assertThat(await(runtime.agents().ask("desk", "d-2", "Refund 900")).text()).contains("returns manager");
        assertThat(refunds.get()).isEqualTo(before + 1);
    }

    @Test
    void replay() throws Exception {
        await(runtime.agents().ask("careful", "replay-me", "Hello"));
        // docs:start:replay
        ReplayReport report = runtime.replay()
                .runReplay("careful", "replay-me", ReplayOptions.sameModel())
                .toCompletableFuture().join();

        assertThat(report.allMatch()).as(report.divergence()).isTrue();
        // docs:end:replay
    }

    @Test
    void skillFolder() throws Exception {
        Path folder = Path.of(getClass().getResource("/skills/refund-desk").toURI());
        // docs:start:skill-kit
        SkillTestKit kit = SkillTestKit.of(SkillFolder.read(folder));

        assertThat(kit.problems()).isEmpty();
        kit.run(SkillTestKit.scenarios(folder.resolve("tests"))).assertPassed();
        // docs:end:skill-kit
    }

    @Test
    void erase() throws Exception {
        await(runtime.agents().ask("careful", "erase-me", Json.text("Hello"), AskOptions.defaults().subject("customer-9")));
        // docs:start:erase
        int deleted = runtime.erase("customer-9").toCompletableFuture().join();
        // docs:end:erase
        assertThat(deleted).isPositive();
    }

}
