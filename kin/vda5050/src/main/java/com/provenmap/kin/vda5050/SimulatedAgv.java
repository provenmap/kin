package com.provenmap.kin.vda5050;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.kin.json.Json;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * An AGV that speaks VDA 5050 version 2 over an {@link MqttLink}, for tests and demos. It takes an order, reaches
 * one node each step, finishes that node's actions, and publishes its state after each step. It answers the instant
 * actions {@code cancelOrder}, {@code startPause} and {@code stopPause}, and ignores an order it already has, as
 * the specification asks. It does not model edges, velocity or a map.
 */
public final class SimulatedAgv implements AutoCloseable {

    private final MqttLink mqtt;
    private final String base;
    private final String manufacturer;
    private final String serialNumber;
    private final ScheduledExecutorService timer;
    private final AtomicLong headerId = new AtomicLong();
    private final List<JsonNode> ordersTaken = new CopyOnWriteArrayList<>();
    private final List<String> instantActions = new CopyOnWriteArrayList<>();

    private String orderId = "";
    private int orderUpdateId;
    private String lastNodeId = "";
    private int lastNodeSequenceId;
    private final List<JsonNode> nodesLeft = new ArrayList<>();
    private final ArrayNode actionStates = Json.array();
    private final ArrayNode errors = Json.array();
    private boolean paused;
    private volatile String failActionType;
    private volatile boolean deaf;

    public SimulatedAgv(MqttLink mqtt, String manufacturer, String serialNumber, Duration step) {
        this(mqtt, "uagv", "v2", manufacturer, serialNumber, step);
    }

    public SimulatedAgv(MqttLink mqtt, String interfaceName, String majorVersion, String manufacturer, String serialNumber,
                        Duration step) {
        this.mqtt = mqtt;
        this.manufacturer = manufacturer;
        this.serialNumber = serialNumber;
        this.base = interfaceName + "/" + majorVersion + "/" + manufacturer + "/" + serialNumber;
        this.timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "simulated-agv-" + serialNumber);
            t.setDaemon(true);
            return t;
        });
        mqtt.subscribe(base + "/order", 0, (topic, payload) -> timer.execute(() -> onOrder(parse(payload))));
        mqtt.subscribe(base + "/instantActions", 0, (topic, payload) -> timer.execute(() -> onInstant(parse(payload))));
        connection("ONLINE");
        timer.execute(this::publishState);
        long ms = Math.max(5, step.toMillis());
        timer.scheduleWithFixedDelay(this::step, ms, ms, TimeUnit.MILLISECONDS);
    }

    /** The next action of this type ends {@code FAILED}. */
    public SimulatedAgv failNextAction(String actionType) {
        this.failActionType = actionType;
        return this;
    }

    /** A deaf AGV ignores orders, as one that is out of radio range does. */
    public SimulatedAgv deaf(boolean value) {
        this.deaf = value;
        return this;
    }

    /** The orders this AGV accepted, without the repeats it ignored. */
    public List<JsonNode> ordersTaken() {
        return List.copyOf(ordersTaken);
    }

    /** The types of the instant actions received, in order. */
    public List<String> instantActions() {
        return List.copyOf(instantActions);
    }

    private static JsonNode parse(byte[] payload) {
        return Json.parse(new String(payload, StandardCharsets.UTF_8));
    }

    private void onOrder(JsonNode order) {
        if (deaf) return;
        String id = order.path("orderId").asText();
        int update = order.path("orderUpdateId").asInt();
        if (id.equals(orderId) && update == orderUpdateId) {
            publishState();   // the same order again: discarded
            return;
        }
        ordersTaken.add(order);
        orderId = id;
        orderUpdateId = update;
        nodesLeft.clear();
        actionStates.removeAll();
        errors.removeAll();
        for (JsonNode n : order.path("nodes")) {
            nodesLeft.add(n);
            for (JsonNode a : n.path("actions")) {
                actionStates.addObject().put("actionId", a.path("actionId").asText()).put("actionType", a.path("actionType").asText())
                        .put("actionStatus", "WAITING");
            }
        }
        publishState();
    }

    private void onInstant(JsonNode msg) {
        for (JsonNode a : msg.path("actions")) {
            String type = a.path("actionType").asText();
            instantActions.add(type);
            switch (type) {
                case "cancelOrder" -> {
                    nodesLeft.clear();
                    for (JsonNode s : actionStates) {
                        if (!"FINISHED".equals(s.path("actionStatus").asText())) ((ObjectNode) s).put("actionStatus", "FAILED");
                    }
                    // A cancelled order is over; its id is kept, as the specification asks.
                    actionStates.removeAll();
                }
                case "startPause" -> paused = true;
                case "stopPause" -> paused = false;
                default -> { }
            }
        }
        publishState();
    }

    private void step() {
        if (paused || nodesLeft.isEmpty()) return;
        JsonNode node = nodesLeft.remove(0);
        lastNodeId = node.path("nodeId").asText();
        lastNodeSequenceId = node.path("sequenceId").asInt();
        for (JsonNode a : node.path("actions")) {
            for (JsonNode s : actionStates) {
                if (!s.path("actionId").asText().equals(a.path("actionId").asText())) continue;
                boolean fail = a.path("actionType").asText().equals(failActionType);
                if (fail) failActionType = null;
                ((ObjectNode) s).put("actionStatus", fail ? "FAILED" : "FINISHED")
                        .put("resultDescription", fail ? "simulated failure" : "ok");
            }
        }
        publishState();
    }

    private void publishState() {
        ObjectNode s = header();
        s.put("orderId", orderId).put("orderUpdateId", orderUpdateId).put("lastNodeId", lastNodeId)
                .put("lastNodeSequenceId", lastNodeSequenceId).put("driving", !nodesLeft.isEmpty() && !paused)
                .put("paused", paused).put("operatingMode", "AUTOMATIC");
        ArrayNode nodeStates = s.putArray("nodeStates");
        for (JsonNode n : nodesLeft) {
            nodeStates.addObject().put("nodeId", n.path("nodeId").asText()).put("sequenceId", n.path("sequenceId").asInt())
                    .put("released", true);
        }
        s.putArray("edgeStates");
        s.set("actionStates", actionStates.deepCopy());
        s.putObject("batteryState").put("batteryCharge", 80.0).put("charging", false);
        s.set("errors", errors.deepCopy());
        s.putObject("safetyState").put("eStop", "NONE").put("fieldViolation", false);
        mqtt.publish(base + "/state", Json.write(s).getBytes(StandardCharsets.UTF_8), 0, false);
    }

    private void connection(String state) {
        ObjectNode c = header().put("connectionState", state);
        mqtt.publish(base + "/connection", Json.write(c).getBytes(StandardCharsets.UTF_8), 1, true);
    }

    private ObjectNode header() {
        return Json.object().put("headerId", headerId.incrementAndGet()).put("timestamp", Instant.now().toString())
                .put("version", Vda5050.VERSION).put("manufacturer", manufacturer).put("serialNumber", serialNumber);
    }

    /** Publishes its state now, as a real AGV does at least every 30 seconds. */
    public void publishStateNow() {
        timer.execute(this::publishState);
    }

    /** Says {@code OFFLINE} and stops. */
    @Override
    public void close() {
        connection("OFFLINE");
        timer.shutdownNow();
    }
}
