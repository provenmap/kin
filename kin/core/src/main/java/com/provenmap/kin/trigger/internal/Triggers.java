package com.provenmap.kin.trigger.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.kin.agent.Overrides;
import com.provenmap.kin.agent.ReplyTarget;
import com.provenmap.kin.internal.Services;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.trigger.Trigger;
import com.provenmap.kin.workflow.internal.WorkflowCommand;
import com.provenmap.kin.workflow.internal.WorkflowEntity;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** The triggers registered on this node, and how they start workflows and sessions. Not part of the public API. */
public final class Triggers {

    private final Map<String, Trigger> byName = new LinkedHashMap<>();
    private Services svc;

    public Triggers(List<Trigger> triggers) {
        for (Trigger t : triggers) {
            if (byName.put(t.name(), t) != null) throw new IllegalArgumentException("Two triggers are named " + t.name());
        }
    }

    public void bind(Services services) {
        this.svc = services;
    }

    public List<Trigger> all() {
        return List.copyOf(byName.values());
    }

    public Trigger get(String name) {
        return byName.get(name);
    }

    /** Starts what the event triggers for {@code eventType} name. Completes when every start has been sent. */
    public CompletionStage<Void> onEvent(String eventType, String key, JsonNode payload) {
        List<CompletableFuture<?>> starts = new ArrayList<>();
        for (Trigger t : byName.values()) {
            if (t.kind() != Trigger.Kind.EVENT || !t.eventType().equals(eventType)) continue;
            ObjectNode ctx = Json.object();
            ctx.set("event", Json.object().put("type", eventType).put("key", key));
            ctx.put("key", key);
            ctx.set("payload", payload == null ? Json.object() : payload);
            String defaultId = t.name() + "|" + key;
            starts.add(fire(t, ctx, defaultId, payload == null ? Json.object() : payload, "trigger:" + t.name() + "/" + key)
                    .toCompletableFuture());
        }
        return CompletableFuture.allOf(starts.toArray(CompletableFuture[]::new));
    }

    /** Starts a schedule trigger's run for {@code slot}. Safe to repeat for the same slot. */
    public CompletionStage<?> onSchedule(Trigger t, Instant slot) {
        ObjectNode ctx = Json.object();
        ctx.set("schedule", Json.object().put("name", t.name()).put("at", slot.toString()));
        return fire(t, ctx, t.name() + "|" + slot, Json.object().put("scheduledAt", slot.toString()),
                "trigger:" + t.name() + "/" + slot);
    }

    /** Starts a schedule trigger's run now, outside its schedule. Works while the trigger is paused. */
    public CompletionStage<?> runNow(String name, String by) {
        Trigger t = byName.get(name);
        if (t == null) return CompletableFuture.failedFuture(new IllegalArgumentException("No trigger named " + name));
        if (t.kind() != Trigger.Kind.SCHEDULE) {
            return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "Only schedule triggers can run now; " + name + " waits for " + t.eventType() + " events"));
        }
        Instant slot = svc.clock.instant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        ObjectNode ctx = Json.object();
        ctx.set("schedule", Json.object().put("name", t.name()).put("at", slot.toString()).put("runBy", by));
        return fire(t, ctx, t.name() + "|now|" + slot, Json.object().put("scheduledAt", slot.toString()).put("runBy", by),
                "trigger:" + t.name() + "/now/" + slot, true);
    }

    private CompletionStage<?> fire(Trigger t, JsonNode ctx, String defaultId, JsonNode defaultInput, String turnId) {
        // Whether the trigger is paused is only known once the policy is loaded.
        return svc.overrides.ready().thenCompose(v -> fire(t, ctx, defaultId, defaultInput, turnId, false)
                .thenApply(x -> (Object) x));
    }

    private CompletionStage<?> fire(Trigger t, JsonNode ctx, String defaultId, JsonNode defaultInput, String turnId,
                                    boolean evenIfPaused) {
        if (!evenIfPaused && svc.overrides.triggerPaused(t.name())) {
            svc.activity.publish("trigger", t.name(), "TriggerSkipped", Json.object().put("reason", "paused"));
            return CompletableFuture.completedFuture(null);
        }
        String id;
        JsonNode input;
        String subject;
        try {
            id = t.idExpression() == null ? defaultId : svc.expressions.evaluate(t.idExpression(), ctx).asText();
            input = t.inputExpression() == null ? defaultInput : svc.expressions.evaluate(t.inputExpression(), ctx);
            subject = t.subjectExpression() == null ? null : svc.expressions.evaluate(t.subjectExpression(), ctx).asText();
        } catch (RuntimeException e) {
            svc.controlEvent("trigger:" + t.name(), "TriggerFailed", "Expression failed: " + e.getMessage());
            return CompletableFuture.completedFuture(null);
        }
        if (id == null || id.isBlank()) {
            svc.controlEvent("trigger:" + t.name(), "TriggerFailed", "The id expression gave an empty id");
            return CompletableFuture.completedFuture(null);
        }
        String by = "trigger:" + t.name();
        svc.activity.publish("trigger", t.name(), "TriggerFired", Json.object().put("target", t.target().name())
                .put("name", t.targetName()).put("id", id)
                // A started workflow reports its own trigger edge (WorkflowStarted), so only agent targets carry one here.
                .put("from", t.target() == Trigger.Target.WORKFLOW ? null : "trigger:" + t.name())
                .put("to", t.target() == Trigger.Target.WORKFLOW ? null : "agent:" + t.targetName()));
        if (t.target() == Trigger.Target.WORKFLOW) {
            JsonNode in = input;
            return svc.sharding().entityRefFor(WorkflowEntity.TYPE_KEY, id)
                    .<WorkflowCommand.StartAck>ask(r -> new WorkflowCommand.Start(t.targetName(), null, in, subject, null,
                            Map.of(), r, by, null), svc.askTimeout)
                    .whenComplete((ack, err) -> {
                        if (err != null || !ack.accepted()) {
                            svc.controlEvent(by, "TriggerFailed", "Could not start " + t.targetName() + " as " + id + ": "
                                    + (err != null ? err.getMessage() : ack.message()));
                        }
                    });
        }
        svc.startTurn(t.targetName(), id, turnId, input, subject, new ReplyTarget.None(), Overrides.NONE);
        return CompletableFuture.completedFuture(null);
    }
}
