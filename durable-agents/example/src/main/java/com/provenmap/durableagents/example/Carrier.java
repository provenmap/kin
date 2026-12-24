package com.provenmap.durableagents.example;

import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.workflow.ExternalTask;
import com.provenmap.durableagents.workflow.ExternalTaskHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A pretend courier company. It accepts a pickup at once, reports it done a few seconds later, and a little after
 * that the warehouse reports the parcel received (the event the workflow waits for).
 *
 * <p>After a node stops, the workflow re-sends the pickup with the same task id from another node; the courier on that
 * node takes it from there. Task ids it already has are ignored, as the library asks of every handler.
 */
final class Carrier implements ExternalTaskHandler {

    private static final Logger log = LoggerFactory.getLogger(Carrier.class);

    private final AtomicReference<DurableAgents> runtime;
    private final Set<String> accepted = ConcurrentHashMap.newKeySet();

    Carrier(AtomicReference<DurableAgents> runtime) {
        this.runtime = runtime;
    }

    @Override
    public CompletionStage<Void> dispatch(ExternalTask task) {
        if (!accepted.add(task.taskId())) return CompletableFuture.completedFuture(null);
        long pickupMs = 3000 + ThreadLocalRandom.current().nextLong(4000);
        String orderId = task.payload().path("orderId").asText();
        CompletableFuture.delayedExecutor(pickupMs, TimeUnit.MILLISECONDS).execute(() ->
                runtime.get().workflows().completeExternalTask(task.taskId(), Json.object().put("pickedUp", true)
                                .put("courier", "demo-carrier").put("tracking", "TRK-" + Math.abs(task.taskId().hashCode() % 1000000)))
                        .whenComplete((r, err) -> {
                            if (err != null) log.warn("Carrier could not report pickup of {}: {}", orderId, err.toString());
                            else if (r.accepted()) parcelArrives(orderId, 0);
                        }));
        return CompletableFuture.completedFuture(null);
    }

    /** Publishes the warehouse event; retries while no workflow is waiting for it yet. */
    private void parcelArrives(String orderId, int attempt) {
        CompletableFuture.delayedExecutor(2500, TimeUnit.MILLISECONDS).execute(() ->
                runtime.get().workflows().publishEvent("parcel-received", orderId, Json.object().put("orderId", orderId)
                                .put("condition", "as described"))
                        .whenComplete((waiters, err) -> {
                            if ((err != null || waiters == 0) && attempt < 10) parcelArrives(orderId, attempt + 1);
                        }));
    }
}
