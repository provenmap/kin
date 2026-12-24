package com.provenmap.durableagents.example;

import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.agent.AskOptions;
import com.provenmap.durableagents.approval.Decision;
import com.provenmap.durableagents.inbox.HumanTask;
import com.provenmap.durableagents.inbox.PendingTask;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.participant.ParticipantId;
import com.provenmap.durableagents.participant.Person;
import com.provenmap.durableagents.viewer.DemoControls;
import com.provenmap.durableagents.workflow.StartOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Makes the demo move: return requests (some started directly, some through the {@code return-requested} event
 * trigger), customer chats, and pretend reviewers who answer tasks after a pause. The returns desk's people answer
 * the tasks given to them; now and then one turns a task down, so it moves to the next person.
 */
final class Traffic implements DemoControls {

    private static final Logger log = LoggerFactory.getLogger(Traffic.class);

    private static final String[] REASONS = {
            "The vase arrived broken in the box", "Wrong size, I ordered a medium", "I changed my mind",
            "Arrived with a cracked lid", "The colour is different from the photo", "Never arrived on time, too late now",
            "I don't need it any more", "Screen scratched on arrival"};
    private static final String[] CHATS = {
            "Hi, where is my order %s?",
            "Order %s arrived damaged. Can I get a refund?",
            "Is a replacement for %s in stock?",
            "My parcel %s came broken, please refund me."};

    private final DurableAgents runtime;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "example-traffic");
        t.setDaemon(true);
        return t;
    });
    private final AtomicInteger seq = new AtomicInteger();
    private final AtomicInteger returns = new AtomicInteger();
    private final Set<String> deciding = ConcurrentHashMap.newKeySet();

    Traffic(DurableAgents runtime) {
        this.runtime = runtime;
    }

    /** How often a return request starts; a chat starts half as often. The viewer's scenario panel can change it. */
    private volatile long everyMillis = 6000;
    private volatile boolean running;

    void startReturns(Duration every) {
        everyMillis = Math.max(200, every.toMillis());
        running = true;
        timer.schedule(this::returnsLoop, 2, TimeUnit.MILLISECONDS);
        timer.schedule(this::chatsLoop, 4000, TimeUnit.MILLISECONDS);
    }

    private void returnsLoop() {
        try {
            oneReturn();
        } finally {
            timer.schedule(this::returnsLoop, everyMillis, TimeUnit.MILLISECONDS);
        }
    }

    private void chatsLoop() {
        try {
            oneChat();
        } finally {
            timer.schedule(this::chatsLoop, everyMillis * 2, TimeUnit.MILLISECONDS);
        }
    }

    // ------------------------------------------------------------------------------------------- demo controls

    @Override
    public double trafficPerMinute() {
        return running ? 60_000.0 / everyMillis : -1;
    }

    @Override
    public void setTrafficPerMinute(double perMinute) {
        if (!running) throw new UnsupportedOperationException("Traffic is off (--no-traffic)");
        everyMillis = Math.max(200, Math.round(60_000.0 / perMinute));
        log.info("Traffic: a return request every {} ms", everyMillis);
    }

    @Override
    public java.util.List<Scenario> scenarios() {
        return java.util.List.of(new Scenario("large-refunds", "Send five large refund requests",
                "Five customers ask the returns assistant to refund orders between 60 and 400. Refunds above 50 wait "
                        + "for finance, so five approvals appear: on the work map as returns-assistant to the finance "
                        + "inbox, and as tasks for people on the floor. The built-in reviewers answer them after a few seconds."));
    }

    @Override
    public java.util.concurrent.CompletionStage<String> run(String scenario) {
        if (!"large-refunds".equals(scenario)) return DemoControls.super.run(scenario);
        java.util.List<String> sessions = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            String order = orderId();
            int total = ((Number) ReturnsTools.order(order).get("total")).intValue();
            if (total <= 60 || total > 400) { i--; continue; }
            String session = "chat-" + seq.incrementAndGet() + "-refund";
            sessions.add(session);
            runtime.agents().ask("returns-assistant", session, Json.text("My parcel " + order + " came broken, please refund me."),
                    AskOptions.defaults().subject("customer-of-" + order).timeout(Duration.ofMinutes(5)));
        }
        return java.util.concurrent.CompletableFuture.completedFuture("Started chats " + String.join(", ", sessions));
    }

    // ------------------------------------------------------------------------------------------- started by hand

    @Override
    public java.util.List<Start> starts() {
        return java.util.List.of(
                new Start("small-damage", "Broken item, small amount",
                        "The classifier agent decides alone. The refund is under 50, so no person is asked. Then label, courier and a robot.",
                        "A customer returns a broken item worth 50 or less. The classifier agent checks the carrier's record and "
                                + "says it is refundable. The workflow refunds it at once, makes a return label and tells the customer. "
                                + "The carrier collects the parcel, and a robot puts it on the shelf."),
                new Start("large-damage", "Broken item, large amount",
                        "The classifier checks the order and the carrier at once. The refund is over 50, so a person has to approve it.",
                        "A customer returns a broken item worth more than 60. The classifier agent checks the order and the "
                                + "carrier's record at the same time. Refunds over 50 need a person, so the workflow picks someone whose "
                                + "limit covers the amount and stops until they answer. Approve, and it refunds, collects and shelves the "
                                + "item. Reject, and it tells the customer no and ends."),
                new Start("wrong-item", "Wrong item sent",
                        "Two agents: the classifier sorts it, then the planner writes its own steps and the workflow runs them.",
                        "A customer got the wrong item. The classifier agent looks up the order and the stock. Then the planner "
                                + "agent writes the steps to put it right: here, reserve a replacement and tell the customer. The workflow "
                                + "checks that plan and runs it, then has the wrong item collected and shelved."),
                new Start("changed-mind", "Changed their mind",
                        "The classifier looks at how often this customer returns things, and the workflow declines.",
                        "A customer no longer wants an item worth more than 30. The classifier agent looks up the order and how "
                                + "often this customer returns things, and says it is not refundable. The workflow tells the customer and "
                                + "ends. Nothing is refunded or collected."),
                new Start("where-is-it", "Chat: where is my order?",
                        "The assistant agent asks another agent, the carrier desk, and passes the answer on.",
                        "A customer asks where their parcel is. No workflow runs: this is a conversation with the assistant agent. "
                                + "It looks up the order, asks the carrier-desk agent, which reads the carrier's tracking record, and "
                                + "answers the customer."),
                new Start("refund-chat", "Chat: please refund me",
                        "The assistant wants to refund more than 50, so it stops and waits for finance.",
                        "A customer asks for a refund of more than 50 in a chat. No workflow runs: the assistant agent looks up the "
                                + "order and tries to refund it. Its refund tool needs approval above 50, so the agent stops until finance "
                                + "answers. Approve, and it refunds and replies. Reject, and it tells the customer a colleague will look at it."));
    }

    /** The orders and people are made up, so whoever watches the demo may answer for them. */
    @Override
    public boolean answersTasks() {
        return true;
    }

    @Override
    public java.util.Map<String, String> agentIcons() {
        return java.util.Map.of("returns-classifier", "tag", "returns-assistant", "chat", "carrier-desk", "pin",
                "returns-planner", "plan", "refund-approver", "approve");
    }

    @Override
    public java.util.List<String> workflows() {
        return java.util.List.of("return-request", "stock-check");
    }

    @Override
    public java.util.concurrent.CompletionStage<Started> start(String name) {
        return switch (name) {
            case "small-damage" -> startReturn("The vase arrived broken in the box", o -> total(o) > 20 && total(o) <= 50);
            case "large-damage" -> startReturn("Screen scratched on arrival", o -> total(o) > 60);
            case "wrong-item" -> startReturn("Wrong size, I ordered a medium", Traffic::replacementInStock);
            case "changed-mind" -> startReturn("I changed my mind", o -> total(o) > 30);
            case "where-is-it" -> startChat("Hi, where is my order %s?", o -> true);
            case "refund-chat" -> startChat("My parcel %s came broken, please refund me.", o -> total(o) > 50);
            default -> DemoControls.super.start(name);
        };
    }

    private java.util.concurrent.CompletionStage<Started> startReturn(String reason, java.util.function.Predicate<String> fits) {
        String order = orderThat(fits);
        String instance = "return-" + seq.incrementAndGet() + "-" + order;
        var input = Json.object().put("orderId", order).put("reason", reason).put("amount", total(order));
        return runtime.workflows().start("return-request", instance, input, StartOptions.defaults().subject("customer-of-" + order))
                .thenApply(v -> new Started("Order " + order + ", amount " + total(order) + ": \"" + reason + "\"", "workflow", instance));
    }

    private java.util.concurrent.CompletionStage<Started> startChat(String text, java.util.function.Predicate<String> fits) {
        String order = orderThat(fits);
        String message = String.format(text, order);
        String session = "chat-" + seq.incrementAndGet();
        // The answer arrives later, on the map; starting does not wait for it.
        runtime.agents().ask("returns-assistant", session, Json.text(message),
                        AskOptions.defaults().subject("customer-of-" + order).timeout(Duration.ofMinutes(5)))
                .whenComplete((r, err) -> { if (err != null) log.warn("Chat {} failed: {}", session, err.toString()); });
        return java.util.concurrent.CompletableFuture.completedFuture(
                new Started("\"" + message + "\"", "session", "returns-assistant|" + session));
    }

    /** A random order the case needs. Ids ending in 7 are left out: the built-in model fumbles those on purpose. */
    static String orderThat(java.util.function.Predicate<String> fits) {
        String order;
        do order = orderId(); while (order.endsWith("7") || !fits.test(order));
        return order;
    }

    private static int total(String order) {
        return ((Number) ReturnsTools.order(order).get("total")).intValue();
    }

    private static boolean replacementInStock(String order) {
        String sku = (String) ReturnsTools.order(order).get("sku");
        return ((Number) new WarehouseTools().stockLevel(sku).get("units")).intValue() > 0;
    }

    @Override
    public String replayModel() {
        return "demo-v2";
    }

    void startReviewer(Duration after, List<Person> people) {
        timer.scheduleWithFixedDelay(() -> review(after), 1, 2, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(() -> people.forEach(p -> reviewAs(p, after)), 1, 2, TimeUnit.SECONDS);
    }

    private static String orderId() {
        return "R-" + (1000 + ThreadLocalRandom.current().nextInt(9000));
    }

    private void oneReturn() {
        int n = seq.incrementAndGet();
        String order = orderId();
        String reason = REASONS[ThreadLocalRandom.current().nextInt(REASONS.length)];
        int amount = ((Number) ReturnsTools.order(order).get("total")).intValue();
        var input = Json.object().put("orderId", order).put("reason", reason).put("amount", amount);
        if (returns.incrementAndGet() % 3 == 0) {
            // A shop front would publish this event; the trigger starts the workflow as return-ev-<key>.
            String key = n + "-" + order;
            runtime.workflows().publishEvent("return-requested", key, input).whenComplete((v, err) -> {
                if (err == null) log.info("Published return-requested {}: {} for {}", key, reason.toLowerCase(), amount);
                else log.warn("Could not publish return-requested {}: {}", key, err.toString());
            });
            return;
        }
        String instance = "return-" + n + "-" + order;
        start(instance, input, order, reason, 1);
    }

    /** Starting is idempotent by instance id, so a start that timed out (say, while a node is stopping) is retried. */
    private void start(String instance, com.fasterxml.jackson.databind.JsonNode input, String order, String reason, int attempt) {
        runtime.workflows().start("return-request", instance, input, StartOptions.defaults().subject("customer-of-" + order))
                .whenComplete((v, err) -> {
                    if (err == null) {
                        log.info("Started workflow {} (return-request v{}): {} for {}", instance, v, reason.toLowerCase(),
                                input.path("amount").asInt());
                    } else if (attempt < 5) {
                        timer.schedule(() -> start(instance, input, order, reason, attempt + 1), 3, TimeUnit.SECONDS);
                    } else {
                        log.warn("Could not start {}: {}", instance, err.toString());
                    }
                });
    }

    private void oneChat() {
        int n = seq.incrementAndGet();
        String order = orderId();
        String text = String.format(CHATS[ThreadLocalRandom.current().nextInt(CHATS.length)], order);
        String session = "chat-" + n;
        runtime.agents().ask("returns-assistant", session, Json.text(text),
                        AskOptions.defaults().subject("customer-of-" + order).timeout(Duration.ofMinutes(3)))
                .whenComplete((r, err) -> {
                    if (err != null) log.warn("Chat {} failed: {}", session, err.toString());
                    else log.info("Chat {}: \"{}\" -> {}", session, text, r.completed() ? r.text() : r.failureKind() + " " + r.message());
                });
    }

    private void review(Duration after) {
        for (String role : List.of("finance", "returns-desk", "returns-lead", "approve-refund", "operator")) {
            runtime.tasks().pending(role).whenComplete((tasks, err) -> {
                if (err != null) return;
                for (PendingTask p : tasks) {
                    HumanTask t = p.task();
                    if (t.createdAt().plus(after).isAfter(Instant.now()) || !deciding.add(t.taskId())) continue;
                    Decision d = switch (t.kind()) {
                        case APPROVAL -> Decision.approve("demo-reviewer");
                        case PROPOSAL -> Decision.performed("Done by hand", "demo-reviewer");
                        case OUTCOME_UNKNOWN -> Decision.markDone(Json.object().put("checkedBy", "demo-reviewer"), "demo-reviewer");
                        case WORKFLOW_TASK -> p.details().path("amount").asDouble() > 100
                                ? Decision.reject("Above the desk's limit", "demo-reviewer")
                                : Decision.approve("demo-reviewer");
                    };
                    runtime.tasks().decide(t.taskId(), d).whenComplete((r, e2) -> {
                        deciding.remove(t.taskId());
                        if (e2 == null) log.info("Demo reviewer ({}) answered {}: {} {}", role, t.title(), d.kind(),
                                r.accepted() ? "" : "(refused: " + r.message() + ")");
                    });
                }
            });
        }
    }

    /** One person on the desk works through their own inbox: approve, reject above their comfort, or pass it on. */
    private void reviewAs(Person person, Duration after) {
        ParticipantId me = person.participantId();
        runtime.tasks().pendingFor(me).whenComplete((tasks, err) -> {
            if (err != null) return;
            for (PendingTask p : tasks) {
                HumanTask t = p.task();
                if (t.createdAt().plus(after).isAfter(Instant.now()) || !deciding.add(t.taskId())) continue;
                if (ThreadLocalRandom.current().nextInt(5) == 0 && !"chen".equals(person.id())) {
                    runtime.tasks().decline(t.taskId(), me.toString(), "On a call").whenComplete((r, e2) -> {
                        deciding.remove(t.taskId());
                        if (e2 == null) log.info("{} passed on {}: {}", person.id(), t.title(), r.accepted() ? "declined" : r.message());
                    });
                    continue;
                }
                Decision d = p.details().path("category").asText().equals("changed_mind")
                        ? Decision.reject("Changed mind, above the no-questions limit", me.toString())
                        : Decision.approve(me.toString());
                runtime.tasks().decide(t.taskId(), d).whenComplete((r, e2) -> {
                    deciding.remove(t.taskId());
                    if (e2 == null) log.info("{} answered {}: {} {}", person.id(), t.title(), d.kind(),
                            r.accepted() ? "" : "(refused: " + r.message() + ")");
                });
            }
        });
    }

    void stop() {
        timer.shutdownNow();
    }
}
