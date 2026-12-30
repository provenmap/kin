package com.provenmap.durableagents;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.agent.AgentReply;
import com.provenmap.durableagents.agent.AskOptions;
import com.provenmap.durableagents.agent.Budget;
import com.provenmap.durableagents.agent.Guardrail;
import com.provenmap.durableagents.agent.MemoryPolicy;
import com.provenmap.durableagents.agent.RetryPolicy;
import com.provenmap.durableagents.agent.TurnResult;
import com.provenmap.durableagents.agent.internal.SessionEvent;
import com.provenmap.durableagents.approval.ApprovalPolicy;
import com.provenmap.durableagents.approval.ApprovalRule;
import com.provenmap.durableagents.approval.Decision;
import com.provenmap.durableagents.inbox.HumanTask;
import com.provenmap.durableagents.inbox.PendingTask;
import com.provenmap.durableagents.json.Description;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ModelException;
import com.provenmap.durableagents.model.ModelGateway;
import com.provenmap.durableagents.model.ModelRequest;
import com.provenmap.durableagents.model.ModelResponse;
import com.provenmap.durableagents.model.PriceTable;
import com.provenmap.durableagents.model.ScriptedModelGateway;
import com.provenmap.durableagents.model.TokenListener;
import com.provenmap.durableagents.payload.InMemoryPayloadStore;
import com.provenmap.durableagents.replay.Replay;
import com.provenmap.durableagents.tool.AgentTool;
import com.provenmap.durableagents.tool.Tool;
import com.provenmap.durableagents.tool.ToolDescriptor;
import com.provenmap.durableagents.tool.ToolInvocation;
import com.provenmap.durableagents.tool.ToolRegistry;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.persistence.testkit.javadsl.PersistenceTestKit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static com.provenmap.durableagents.TestSupport.await;
import static com.provenmap.durableagents.TestSupport.waitUntil;
import static com.provenmap.durableagents.model.ScriptedModelGateway.*;
import static org.assertj.core.api.Assertions.assertThat;

class AgentSessionTest {

    static ActorTestKit kit;
    static DurableAgents runtime;
    static PersistenceTestKit journal;
    static InMemoryPayloadStore payloads = new InMemoryPayloadStore();
    static final ShopTools shop = new ShopTools();
    static final List<ControlEvent> controlEvents = new CopyOnWriteArrayList<>();

    /** The model each test sets for itself; agents route by model name to these scripts. */
    static final Map<String, ModelGateway> models = new java.util.concurrent.ConcurrentHashMap<>();

    public static class ShopTools {
        final AtomicInteger refunds = new AtomicInteger();
        final List<String> refundKeys = new CopyOnWriteArrayList<>();
        final List<String> idempotentKeys = new CopyOnWriteArrayList<>();

        @AgentTool(description = "Looks up an order", readOnly = true)
        public Map<String, Object> lookupOrder(@Description("The order id") String orderId) {
            return Map.of("orderId", orderId, "total", 120, "status", "delivered");
        }

        @AgentTool(description = "Refunds an order")
        public Map<String, Object> issueRefund(String orderId, double amount, ToolInvocation inv) {
            refunds.incrementAndGet();
            refundKeys.add(inv.idempotencyKey());
            return Map.of("refunded", amount, "orderId", orderId);
        }
    }

    /** A tool whose calls wait until the test releases them. */
    static final class GateTool implements Tool {
        final String name;
        final boolean idempotent;
        final List<CompletableFuture<JsonNode>> calls = new CopyOnWriteArrayList<>();
        final List<String> keys = new CopyOnWriteArrayList<>();

        boolean readOnly;

        GateTool(String name, boolean idempotent) {
            this.name = name;
            this.idempotent = idempotent;
        }

        static GateTool readOnly(String name) {
            GateTool t = new GateTool(name, false);
            t.readOnly = true;
            return t;
        }

        @Override
        public ToolDescriptor descriptor() {
            return new ToolDescriptor(name, "Waits for the test", Json.parse("{\"type\":\"object\"}"), null, readOnly,
                    idempotent, null);
        }

        @Override
        public CompletionStage<JsonNode> invoke(ToolInvocation invocation) {
            keys.add(invocation.idempotencyKey());
            CompletableFuture<JsonNode> f = new CompletableFuture<>();
            calls.add(f);
            return f;
        }
    }

    static final GateTool gateOnce = new GateTool("ship_parcel", false);
    static final GateTool gateIdem = new GateTool("reserve_stock", true);
    static final GateTool gateRead = GateTool.readOnly("check_stock");

    @BeforeAll
    static void start() {
        kit = TestSupport.testKit();
        journal = PersistenceTestKit.create(kit.system());
        ToolRegistry tools = new ToolRegistry().registerAnnotated(shop).register(gateOnce).register(gateIdem).register(gateRead);
        ModelGateway router = (req, listener) -> {
            ModelGateway g = models.get(req.model());
            if (g == null) return CompletableFuture.failedFuture(new ModelException(ModelException.Kind.UNKNOWN_MODEL, req.model()));
            return g.call(req, listener);
        };
        DurableAgents.Builder b = DurableAgents.builder(kit.system())
                .modelGateway(router)
                .payloadStore(payloads)
                .tools(tools)
                .prices(PriceTable.free().price("priced", "1000", "1000"))
                .approvalPolicy(new ApprovalPolicy() {
                    @Override
                    public JsonNode limits(String agentType) {
                        return Json.object().put("refundLimit", 50);
                    }
                })
                .listener(new DurableAgentsListener() {
                    @Override
                    public void onControlEvent(ControlEvent event) {
                        controlEvents.add(event);
                    }
                });
        for (String type : List.of("plain", "tooluser", "refunder", "proposer", "structured", "budgeted", "daily",
                "crashy", "toolcrash", "pausable", "fallback", "streamer", "summariser", "guarded", "capped", "dailycap")) {
            b.agent(def(type, "1").build());
        }
        b.agent(def("versioned", "1").prompt("versioned-prompt", "1", "Version one").build());
        b.agent(def("versioned", "2").prompt("versioned-prompt", "2", "Version two").build());
        b.agent(def("refunder", "1").tool("lookup_order")
                .tool("issue_refund", ApprovalRule.above("args.amount > limits.refundLimit", "finance")).build());
        b.agent(def("proposer", "1").tool("issue_refund", ApprovalRule.proposeOnly("ops")).build());
        b.agent(def("structured", "1").outputType(Verdict.class).build());
        b.agent(def("budgeted", "1").budget(Budget.unlimited().perSession(0, "0.5")).model("priced").build());
        b.agent(def("daily", "1").budget(Budget.unlimited().perDay(400, null)).build());
        b.agent(def("capped", "1").budget(Budget.unlimited().perSession(600, null)).build());
        b.agent(def("dailycap", "1").budget(Budget.unlimited().perDay(3000, null)).build());
        b.agent(def("toolcrash", "1").tool("ship_parcel").tool("reserve_stock").tool("check_stock").build());
        b.agent(def("fallback", "1").model("flaky", "steady")
                .modelRetries(new RetryPolicy(2, Duration.ofMillis(10), Duration.ofMillis(20))).build());
        b.agent(def("summariser", "1").memory(MemoryPolicy.summariseAfter(4, 2)).build());
        b.agent(def("guarded", "1").guardrail((type, out) -> out.path("text").asText().contains("forbidden")
                ? Guardrail.Result.block("contains a forbidden word") : Guardrail.Result.pass()).build());
        runtime = b.start();
    }

    record Verdict(String decision, int score) {}

    static AgentDefinition.Builder def(String type, String version) {
        return AgentDefinition.builder(type, version)
                .prompt(type + "-prompt", "1", "You are the " + type + " agent.")
                .model(type)
                .tool("lookup_order");
    }

    @AfterAll
    static void stop() {
        kit.shutdownTestKit();
    }

    static void script(String model, Function<ModelRequest, ModelResponse> script) {
        models.put(model, new ScriptedModelGateway(script));
    }

    static List<Object> events(String type, String sessionId) {
        return journal.persistedInStorage(Replay.PersistenceIds.session(type, sessionId));
    }

    static long count(List<Object> events, Class<?> type) {
        return events.stream().filter(type::isInstance).count();
    }

    // ------------------------------------------------------------------------------------------------

    @Test
    void answersAndKeepsTextOutOfTheJournal() {
        script("plain", r -> reply(r, "Your parcel arrives on Tuesday."));
        TurnResult r = await(runtime.agents().ask("plain", "s1", "Where is my parcel, Alice Example?"));
        assertThat(r.completed()).isTrue();
        assertThat(r.text()).isEqualTo("Your parcel arrives on Tuesday.");
        assertThat(r.agentVersion()).isEqualTo("1");
        List<Object> ev = events("plain", "s1");
        assertThat(ev).hasAtLeastOneElementOfType(SessionEvent.TurnStarted.class)
                .hasAtLeastOneElementOfType(SessionEvent.ModelCallStarted.class)
                .hasAtLeastOneElementOfType(SessionEvent.ModelCallFinished.class)
                .hasAtLeastOneElementOfType(SessionEvent.TurnCompleted.class);
        String journalText = ev.toString();
        assertThat(journalText).doesNotContain("Alice").doesNotContain("Tuesday");
        SessionEvent.ModelCallStarted started = (SessionEvent.ModelCallStarted) ev.stream()
                .filter(SessionEvent.ModelCallStarted.class::isInstance).findFirst().orElseThrow();
        assertThat(started.agentVersion()).isEqualTo("1");
        assertThat(started.promptVersion()).isEqualTo("1");
        assertThat(started.model()).isEqualTo("plain");
    }

    @Test
    void callsToolsAndFeedsResultsBack() {
        script("tooluser", r -> hasToolResult(r, "lookup_order")
                ? reply(r, "Order status: " + Json.parse(toolResult(r, "lookup_order")).path("status").asText())
                : callTool(r, "Let me look.", "lookup_order", Map.of("orderId", "A1")));
        TurnResult r = await(runtime.agents().ask("tooluser", "s1", "Status of A1?"));
        assertThat(r.text()).isEqualTo("Order status: delivered");
        List<Object> ev = events("tooluser", "s1");
        assertThat(count(ev, SessionEvent.ToolCallStarted.class)).isEqualTo(1);
        assertThat(count(ev, SessionEvent.ModelCallFinished.class)).isEqualTo(2);
    }

    @Test
    void unknownToolAndBadArgumentsGoBackToTheModel() {
        AtomicInteger n = new AtomicInteger();
        script("tooluser", r -> switch (n.getAndIncrement()) {
            case 0 -> callTool(r, "", "delete_everything", Map.of());
            case 1 -> callTool(r, "", "lookup_order", Map.of("wrong", 1));
            default -> reply(r, "Gave up: " + toolResult(r, "lookup_order"));
        });
        TurnResult r = await(runtime.agents().ask("tooluser", "s2", "Try"));
        assertThat(r.text()).contains("Invalid arguments");
    }

    @Test
    void asksForApprovalAboveTheLimitAndRunsAfterApproval() {
        script("refunder", r -> hasToolResult(r, "issue_refund")
                ? reply(r, "Refund result: " + toolResult(r, "issue_refund"))
                : callTool(r, "The order was damaged, refunding in full.", "issue_refund",
                Map.of("orderId", "A1", "amount", 120)));
        int before = shop.refunds.get();
        List<AgentReply.ApprovalPending> pending = new CopyOnWriteArrayList<>();
        CompletionStage<TurnResult> f = runtime.agents().ask("refunder", "big", Json.text("Refund A1"),
                AskOptions.defaults().onApprovalPending(pending::add));
        waitUntil(Duration.ofSeconds(5), () -> !pending.isEmpty());
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.tasks().pending("finance")).stream()
                .anyMatch(t -> t.task().taskId().equals(pending.get(0).taskId())));
        List<PendingTask> tasks = await(runtime.tasks().pending("finance"));
        PendingTask task = tasks.stream().filter(t -> t.task().taskId().equals(pending.get(0).taskId())).findFirst().orElseThrow();
        assertThat(task.task().kind()).isEqualTo(HumanTask.Kind.APPROVAL);
        assertThat(task.details().path("args").path("amount").asInt()).isEqualTo(120);
        assertThat(task.details().path("reason").asText()).contains("damaged");
        assertThat(shop.refunds.get()).isEqualTo(before);

        Tasks.DecisionResult wrong = await(runtime.tasks().decide(task.task().taskId(), Decision.performed("x", "bob")));
        assertThat(wrong.accepted()).isFalse();
        Tasks.DecisionResult ok = await(runtime.tasks().decide(task.task().taskId(), Decision.approve("bob")));
        assertThat(ok.accepted()).isTrue();
        TurnResult r = await(f);
        assertThat(r.text()).contains("refunded");
        assertThat(shop.refunds.get()).isEqualTo(before + 1);
        assertThat(await(runtime.tasks().pending("finance"))).noneMatch(t -> t.task().taskId().equals(task.task().taskId()));
        List<Object> ev = events("refunder", "big");
        assertThat(count(ev, SessionEvent.ApprovalRequested.class)).isEqualTo(1);
        assertThat(count(ev, SessionEvent.ApprovalDecided.class)).isEqualTo(1);
    }

    @Test
    void rejectionGoesBackToTheModelAndSmallRefundsNeedNoApproval() {
        script("refunder", r -> {
            String last = lastUserText(r);
            int amount = last.contains("small") ? 20 : 500;
            return hasToolResult(r, "issue_refund") ? reply(r, "Result: " + toolResult(r, "issue_refund"))
                    : callTool(r, "", "issue_refund", Map.of("orderId", "A2", "amount", amount));
        });
        int before = shop.refunds.get();
        TurnResult small = await(runtime.agents().ask("refunder", "small", "A small refund"));
        assertThat(small.text()).contains("refunded");
        assertThat(shop.refunds.get()).isEqualTo(before + 1);

        List<AgentReply.ApprovalPending> pending = new CopyOnWriteArrayList<>();
        CompletionStage<TurnResult> f = runtime.agents().ask("refunder", "rejected", Json.text("A large refund"),
                AskOptions.defaults().onApprovalPending(pending::add));
        waitUntil(Duration.ofSeconds(5), () -> !pending.isEmpty());
        await(runtime.tasks().decide(pending.get(0).taskId(), Decision.reject("Not eligible", "carol")));
        TurnResult r = await(f);
        assertThat(r.text()).contains("rejected").contains("Not eligible");
        assertThat(shop.refunds.get()).isEqualTo(before + 1);
    }

    @Test
    void proposeOnlyLetsAPersonPerformTheAction() {
        script("proposer", r -> hasToolResult(r, "issue_refund") ? reply(r, "Done: " + toolResult(r, "issue_refund"))
                : callTool(r, "Suggest refund", "issue_refund", Map.of("orderId", "A3", "amount", 5)));
        int before = shop.refunds.get();
        List<AgentReply.ApprovalPending> pending = new CopyOnWriteArrayList<>();
        CompletionStage<TurnResult> f = runtime.agents().ask("proposer", "p1", Json.text("refund"),
                AskOptions.defaults().onApprovalPending(pending::add));
        waitUntil(Duration.ofSeconds(5), () -> !pending.isEmpty());
        waitUntil(Duration.ofSeconds(5), () -> !await(runtime.tasks().pending("ops")).isEmpty());
        PendingTask t = await(runtime.tasks().pending("ops")).get(0);
        assertThat(t.task().kind()).isEqualTo(HumanTask.Kind.PROPOSAL);
        assertThat(await(runtime.tasks().decide(t.task().taskId(), Decision.approve("dan"))).accepted()).isFalse();
        await(runtime.tasks().decide(t.task().taskId(), Decision.performed("Refunded by hand", "dan")));
        assertThat(await(f).text()).contains("performedByHuman");
        assertThat(shop.refunds.get()).isEqualTo(before);
    }

    @Test
    void retriesOutputThatDoesNotMatchTheSchema() {
        AtomicInteger n = new AtomicInteger();
        script("structured", r -> n.getAndIncrement() == 0 ? reply(r, "I think yes")
                : reply(r, "```json\n{\"decision\":\"approve\",\"score\":7}\n```"));
        TurnResult r = await(runtime.agents().ask("structured", "s1", "Decide"));
        assertThat(r.completed()).isTrue();
        assertThat(r.output().path("decision").asText()).isEqualTo("approve");
        assertThat(count(events("structured", "s1"), SessionEvent.OutputRejected.class)).isEqualTo(1);

        script("structured", r2 -> reply(r2, "never JSON"));
        TurnResult failed = await(runtime.agents().ask("structured", "s2", "Decide"));
        assertThat(failed.completed()).isFalse();
        assertThat(failed.failureKind()).isEqualTo("INVALID_OUTPUT");
    }

    @Test
    void stopsWhenTheSessionBudgetRunsOut() {
        script("priced", r -> reply(r, "x".repeat(400)));
        TurnResult first = await(runtime.agents().ask("budgeted", "s1", "hello"));
        assertThat(first.completed()).as(first.toString()).isTrue();
        assertThat(first.cost()).isGreaterThan(BigDecimal.ZERO);
        TurnResult second = await(runtime.agents().ask("budgeted", "s1", "again"));
        TurnResult third = second.completed() ? await(runtime.agents().ask("budgeted", "s1", "again")) : second;
        assertThat(third.completed()).isFalse();
        assertThat(third.failureKind()).isEqualTo("BUDGET");
        assertThat(controlEvents).anyMatch(e -> e.kind().equals("BudgetExceeded") && e.source().contains("budgeted"));
        assertThat(count(events("budgeted", "s1"), SessionEvent.BudgetExceeded.class)).isEqualTo(1);
        // The spend budget holds: each reply was cut to what the budget had left.
        BigDecimal spent = events("budgeted", "s1").stream().filter(e -> e instanceof SessionEvent.ModelCallFinished)
                .map(e -> ((SessionEvent.ModelCallFinished) e).cost()).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(spent).isLessThanOrEqualTo(new BigDecimal("0.5"));
    }

    @Test
    void aSessionTokenBudgetIsNeverExceeded() {
        script("capped", r -> reply(r, "x".repeat(4000)));
        TurnResult last = null;
        for (int i = 0; i < 10; i++) {
            last = await(runtime.agents().ask("capped", "c1", "tell me everything " + i));
            if (!last.completed()) break;
        }
        assertThat(last.completed()).isFalse();
        assertThat(last.failureKind()).isEqualTo("BUDGET");
        long used = events("capped", "c1").stream().filter(e -> e instanceof SessionEvent.ModelCallFinished)
                .mapToLong(e -> ((SessionEvent.ModelCallFinished) e).inputTokens() + ((SessionEvent.ModelCallFinished) e).outputTokens())
                .sum();
        assertThat(used).isPositive().isLessThanOrEqualTo(600);
    }

    @Test
    void aDailyBudgetHoldsWhenSessionsRunAtOnce() {
        script("dailycap", r -> reply(r, "y".repeat(4000)));
        List<CompletableFuture<TurnResult>> asks = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            asks.add(runtime.agents().ask("dailycap", "dc" + i, "hello " + i).toCompletableFuture());
        }
        List<TurnResult> results = asks.stream().map(f -> await(f)).toList();
        long used = 0;
        for (int i = 0; i < 12; i++) {
            used += events("dailycap", "dc" + i).stream().filter(e -> e instanceof SessionEvent.ModelCallFinished)
                    .mapToLong(e -> ((SessionEvent.ModelCallFinished) e).inputTokens() + ((SessionEvent.ModelCallFinished) e).outputTokens())
                    .sum();
        }
        assertThat(results).anyMatch(TurnResult::completed);
        assertThat(results).anyMatch(r -> "BUDGET".equals(r.failureKind()));
        assertThat(used).isLessThanOrEqualTo(3000);
    }

    @Test
    void theDailyBudgetSpansSessions() {
        script("daily", r -> reply(r, "ok"));
        int completed = 0;
        TurnResult last = null;
        for (int i = 0; i < 60; i++) {
            last = await(runtime.agents().ask("daily", "d" + i, "hi"));
            if (last.completed()) completed++;
            else break;
        }
        assertThat(completed).as(String.valueOf(last))
                .isGreaterThan(0).isLessThan(60);
        assertThat(last.failureKind()).isEqualTo("BUDGET");
        assertThat(last.message()).contains("Daily token budget");
    }

    @Test
    void remakesAModelCallThatWasInFlightDuringACrash() {
        AtomicInteger calls = new AtomicInteger();
        models.put("crashy", (req, listener) -> {
            if (calls.incrementAndGet() == 1) return new CompletableFuture<>(); // never answers
            return CompletableFuture.completedFuture(reply(req, "second time lucky"));
        });
        AtomicBoolean discarded = new AtomicBoolean();
        CompletionStage<TurnResult> f = runtime.agents().ask("crashy", "c1", Json.text("hi"),
                AskOptions.defaults().onDiscardPartial(() -> discarded.set(true)));
        waitUntil(Duration.ofSeconds(5), () -> calls.get() == 1);
        runtime.agents().simulateCrash("crashy", "c1");
        TurnResult r = await(f);
        assertThat(r.text()).isEqualTo("second time lucky");
        assertThat(calls.get()).isEqualTo(2);
        assertThat(discarded.get()).isTrue();
        List<Object> ev = events("crashy", "c1");
        assertThat(count(ev, SessionEvent.ModelCallStarted.class)).isEqualTo(1);
        assertThat(count(ev, SessionEvent.ModelCallFinished.class)).isEqualTo(1);
    }

    @Test
    void sendsAnUnfinishedNonIdempotentToolCallToAPersonAndNeverReasksTheModel() {
        AtomicInteger modelCalls = new AtomicInteger();
        script("toolcrash", r -> {
            modelCalls.incrementAndGet();
            return hasToolResult(r, "ship_parcel") ? reply(r, "Shipped: " + toolResult(r, "ship_parcel"))
                    : callTool(r, "", "ship_parcel", Map.of("orderId", "A9"));
        });
        int gateCalls = gateOnce.calls.size();
        List<AgentReply.ApprovalPending> pending = new CopyOnWriteArrayList<>();
        CompletionStage<TurnResult> f = runtime.agents().ask("toolcrash", "t1", Json.text("ship it"),
                AskOptions.defaults().onApprovalPending(pending::add));
        waitUntil(Duration.ofSeconds(5), () -> gateOnce.calls.size() == gateCalls + 1);
        runtime.agents().simulateCrash("toolcrash", "t1");
        waitUntil(Duration.ofSeconds(5), () -> !pending.isEmpty());
        assertThat(gateOnce.calls).hasSize(gateCalls + 1);  // not called again
        assertThat(modelCalls.get()).isEqualTo(1);          // the recorded answer was read, not re-asked
        // The inbox is updated by the task entity, so it can lag the callback by a moment.
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.tasks().pending("operator")).stream()
                .anyMatch(t -> t.task().taskId().equals(pending.get(0).taskId())));
        PendingTask task = await(runtime.tasks().pending("operator")).stream()
                .filter(t -> t.task().taskId().equals(pending.get(0).taskId())).findFirst().orElseThrow();
        assertThat(task.task().kind()).isEqualTo(HumanTask.Kind.OUTCOME_UNKNOWN);
        await(runtime.tasks().decide(task.task().taskId(), Decision.markDone(Json.object().put("tracking", "T-1"), "erin")));
        TurnResult r = await(f);
        assertThat(r.text()).contains("T-1");
        assertThat(modelCalls.get()).isEqualTo(2);
    }

    @Test
    void retriesAnUnfinishedIdempotentToolCallWithTheSameKey() {
        script("toolcrash", r -> hasToolResult(r, "reserve_stock") ? reply(r, "Reserved")
                : callTool(r, "", "reserve_stock", Map.of("sku", "S1")));
        int before = gateIdem.calls.size();
        CompletionStage<TurnResult> f = runtime.agents().ask("toolcrash", "t2", "reserve");
        waitUntil(Duration.ofSeconds(5), () -> gateIdem.calls.size() == before + 1);
        runtime.agents().simulateCrash("toolcrash", "t2");
        waitUntil(Duration.ofSeconds(5), () -> gateIdem.calls.size() == before + 2);
        assertThat(gateIdem.keys.get(before)).isEqualTo(gateIdem.keys.get(before + 1));
        gateIdem.calls.get(before + 1).complete(Json.object().put("ok", true));
        assertThat(await(f).text()).isEqualTo("Reserved");
    }

    @Test
    void repeatsAnUnfinishedReadOnlyToolCallWithoutAskingAPerson() {
        script("toolcrash", r -> hasToolResult(r, "check_stock") ? reply(r, "In stock")
                : callTool(r, "", "check_stock", Map.of("sku", "S1")));
        int before = gateRead.calls.size();
        List<AgentReply.ApprovalPending> pending = new CopyOnWriteArrayList<>();
        CompletionStage<TurnResult> f = runtime.agents().ask("toolcrash", "t3", Json.text("is it in stock?"),
                AskOptions.defaults().onApprovalPending(pending::add));
        waitUntil(Duration.ofSeconds(5), () -> gateRead.calls.size() == before + 1);
        runtime.agents().simulateCrash("toolcrash", "t3");
        // Not marked idempotent, but it only reads: the call is made again.
        waitUntil(Duration.ofSeconds(5), () -> gateRead.calls.size() == before + 2);
        gateRead.calls.get(before + 1).complete(Json.object().put("inStock", true));
        assertThat(await(f).text()).isEqualTo("In stock");
        assertThat(pending).isEmpty();
    }

    @Test
    void pausingAnAgentTypeHoldsItsSessionsUntilResumed() {
        AtomicInteger calls = new AtomicInteger();
        script("pausable", r -> {
            calls.incrementAndGet();
            return reply(r, "resumed answer");
        });
        await(runtime.agents().pause("pausable", "ops-lead"));
        waitUntil(Duration.ofSeconds(5), () -> runtime.services().control.isPaused("pausable"));
        CompletionStage<TurnResult> f = runtime.agents().ask("pausable", "p1", "hello");
        waitUntil(Duration.ofSeconds(5), () -> await(runtime.agents().view("pausable", "p1")).paused());
        assertThat(calls.get()).isEqualTo(0);
        await(runtime.agents().resume("pausable", "ops-lead"));
        assertThat(await(f).text()).isEqualTo("resumed answer");
    }

    @Test
    void rollsBackToAPreviousVersion() {
        script("versioned", r -> reply(r, r.messages().get(0).content()));
        assertThat(await(runtime.agents().ask("versioned", "v1", "hi")).text()).startsWith("Version two");
        await(runtime.agents().rollback("versioned", "1", "ops-lead"));
        waitUntil(Duration.ofSeconds(5), () -> "1".equals(runtime.services().control.activeVersion("versioned")));
        TurnResult r = await(runtime.agents().ask("versioned", "v2", "hi"));
        assertThat(r.text()).startsWith("Version one");
        assertThat(r.agentVersion()).isEqualTo("1");
    }

    @Test
    void fallsBackToTheSecondModelAfterRetries() {
        AtomicInteger flaky = new AtomicInteger();
        models.put("flaky", (req, l) -> {
            flaky.incrementAndGet();
            return CompletableFuture.failedFuture(new ModelException(ModelException.Kind.TRANSIENT, "overloaded"));
        });
        script("steady", r -> reply(r, "from steady"));
        TurnResult r = await(runtime.agents().ask("fallback", "f1", "hi"));
        assertThat(r.text()).isEqualTo("from steady");
        assertThat(r.model()).isEqualTo("steady");
        assertThat(flaky.get()).isEqualTo(2);
    }

    @Test
    void streamsTokens() {
        models.put("streamer", new ScriptedModelGateway(r -> reply(r, "one two three four")).streamInChunksOf(4));
        List<String> tokens = Collections.synchronizedList(new ArrayList<>());
        TurnResult r = await(runtime.agents().ask("streamer", "s1", Json.text("go"), AskOptions.defaults().onToken(tokens::add)));
        assertThat(String.join("", tokens)).isEqualTo("one two three four");
        assertThat(r.text()).isEqualTo("one two three four");
    }

    @Test
    void summarisesLongHistory() {
        script("summariser", r -> r.messages().get(0).content().startsWith("You summarise")
                ? reply(r, "Earlier the user said hello several times.") : reply(r, "reply " + r.messages().size()));
        for (int i = 0; i < 4; i++) await(runtime.agents().ask("summariser", "s1", "hello " + i));
        assertThat(count(events("summariser", "s1"), SessionEvent.HistorySummarised.class)).isGreaterThanOrEqualTo(1);
        TurnResult r = await(runtime.agents().ask("summariser", "s1", "and now"));
        assertThat(r.completed()).isTrue();
    }

    @Test
    void guardrailsBlockOutput() {
        script("guarded", r -> reply(r, "this is forbidden"));
        TurnResult r = await(runtime.agents().ask("guarded", "g1", "hi"));
        assertThat(r.failureKind()).isEqualTo("GUARDRAIL");
    }

    @Test
    void answersARepeatedTurnIdFromTheRecord() {
        AtomicInteger calls = new AtomicInteger();
        script("plain", r -> {
            calls.incrementAndGet();
            return reply(r, "once");
        });
        TurnResult a = await(runtime.agents().ask("plain", "rep", Json.text("hi"), AskOptions.defaults().turnId("t-1")));
        TurnResult b = await(runtime.agents().ask("plain", "rep", Json.text("hi"), AskOptions.defaults().turnId("t-1")));
        assertThat(a.text()).isEqualTo("once");
        assertThat(b.text()).isEqualTo("once");
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void erasingASubjectRemovesTheirTextButKeepsTheJournal() {
        script("plain", r -> reply(r, "Hello Bob"));
        await(runtime.agents().ask("plain", "erase-me", Json.text("I am Bob"), AskOptions.defaults().subject("customer-42")));
        int eventsBefore = events("plain", "erase-me").size();
        int removed = await(runtime.erase("customer-42"));
        assertThat(removed).isGreaterThanOrEqualTo(4);
        assertThat(events("plain", "erase-me")).hasSize(eventsBefore);
        var report = await(runtime.replay().stepReplay("plain", "erase-me", com.provenmap.durableagents.replay.ReplayOptions.sameModel()));
        assertThat(report.notes()).anyMatch(n -> n.startsWith("Not replayable"));
    }

    @Test
    void listenerTokensUnused() {
        assertThat(TokenListener.NONE).isNotNull();
    }
}
