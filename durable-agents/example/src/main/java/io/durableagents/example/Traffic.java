package io.durableagents.example;

import io.durableagents.DurableAgents;
import io.durableagents.agent.AskOptions;
import io.durableagents.approval.Decision;
import io.durableagents.inbox.HumanTask;
import io.durableagents.inbox.PendingTask;
import io.durableagents.json.Json;
import io.durableagents.participant.ParticipantId;
import io.durableagents.participant.Person;
import io.durableagents.viewer.DemoControls;
import io.durableagents.workflow.StartOptions;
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
