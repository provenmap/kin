package com.provenmap.kin.vda5050;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.robot.FleetConnector;
import com.provenmap.kin.robot.RobotCommand;
import com.provenmap.kin.robot.RobotInfo;
import com.provenmap.kin.robot.TaskUpdate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A {@link FleetConnector} for AGVs that speak VDA 5050 version 2 over MQTT.
 *
 * <pre>{@code
 * MqttLink mqtt = PahoMqttLink.connect("ssl://broker.example.com:8883", "kin-1", options);
 * Vda5050Connector agvs = Vda5050Connector.builder(mqtt)
 *         .agv(Vda5050.Agv.of("agv-7", "acme", "0007", "move-pallet"))
 *         .build();
 * Kin kin = Kin.on(storage).fleet(Vda5050.type("agv"), agvs).start();
 * }</pre>
 *
 * <p>What it does with each command and message:
 * <ul>
 *   <li>{@code ASSIGN} publishes an order on {@code <interface>/<major>/<manufacturer>/<serial>/order}. The
 *       {@code orderId} is the command's idempotency key, so an AGV that gets the order twice acts once. The send
 *       counts as done when the AGV's state shows that {@code orderId}; with no such state within
 *       {@link Builder#acceptTimeout} it fails and the robot's entity sends the order again.</li>
 *   <li>{@code CANCEL}, {@code PAUSE} and {@code RESUME} publish the instant actions {@code cancelOrder},
 *       {@code startPause} and {@code stopPause}.</li>
 *   <li>A state message is the robot's report and its heartbeat. For the order in hand: a new
 *       {@code lastNodeId} is a milestone; no node or edge left, not driving and every action {@code FINISHED} is
 *       {@code DONE}; a {@code FAILED} action or a {@code FATAL} error is {@code FAULT}, so the step's retry gives
 *       the task to another AGV.</li>
 *   <li>A connection message sets the robot online ({@code ONLINE}) or offline.</li>
 * </ul>
 *
 * <p>The AGVs are listed when the connector is built; it does not discover them.
 */
public final class Vda5050Connector implements FleetConnector<JsonNode> {

    private static final Logger log = LoggerFactory.getLogger(Vda5050Connector.class);

    public static final class Builder {
        private final MqttLink mqtt;
        private String interfaceName = "uagv";
        private String majorVersion = "v2";
        private final Map<String, Vda5050.Agv> agvs = new LinkedHashMap<>();
        private OrderMapper orders = OrderMapper.fromInput();
        private Duration acceptTimeout = Duration.ofSeconds(10);
        private Duration silenceLimit = Duration.ofSeconds(90);
        private int qos = 0;

        private Builder(MqttLink mqtt) {
            this.mqtt = java.util.Objects.requireNonNull(mqtt, "mqtt");
        }

        /** The first topic level; {@code uagv} unless set. */
        public Builder interfaceName(String name) {
            this.interfaceName = name;
            return this;
        }

        /** The second topic level; {@code v2} unless set. */
        public Builder majorVersion(String version) {
            this.majorVersion = version;
            return this;
        }

        public Builder agv(Vda5050.Agv agv) {
            agvs.put(agv.robotId(), agv);
            return this;
        }

        /** How a task becomes an order's nodes and edges; {@link OrderMapper#fromInput()} unless set. */
        public Builder orders(OrderMapper mapper) {
            this.orders = mapper;
            return this;
        }

        /** How long an order waits for a state message that shows it before the send counts as failed; 10 seconds unless set. */
        public Builder acceptTimeout(Duration timeout) {
            this.acceptTimeout = timeout;
            return this;
        }

        /**
         * How long an online AGV may send no state before it counts as offline; 90 seconds unless set (VDA 5050
         * asks for a state at least every 30 seconds).
         */
        public Builder silenceLimit(Duration limit) {
            this.silenceLimit = limit;
            return this;
        }

        /** The MQTT quality of service for orders, instant actions and the state subscription; 0 unless set, as VDA 5050 recommends. */
        public Builder qos(int value) {
            this.qos = value;
            return this;
        }

        public Vda5050Connector build() {
            if (agvs.isEmpty()) throw new IllegalStateException("List at least one AGV with agv(...)");
            return new Vda5050Connector(this);
        }
    }

    public static Builder builder(MqttLink mqtt) {
        return new Builder(mqtt);
    }

    private final MqttLink mqtt;
    private final String prefix;
    private final Map<String, Vda5050.Agv> agvs;
    private final Map<String, String> robotByTopic = new ConcurrentHashMap<>();
    private final OrderMapper orders;
    private final Duration acceptTimeout;
    private final Duration silenceLimit;
    private final int qos;
    private final AtomicLong headerId = new AtomicLong();
    /** Orders published and not yet seen in a state message, by robot id. */
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    /** The last node reported as a milestone, by robot id, as "orderId|lastNodeId". */
    private final Map<String, String> lastNode = new ConcurrentHashMap<>();
    /** The order whose end the entity has recorded, by robot id. */
    private final Map<String, String> closed = new ConcurrentHashMap<>();
    private volatile Listener<JsonNode> listener;

    private record Pending(String orderId, CompletableFuture<Void> accepted) {}

    private Vda5050Connector(Builder b) {
        this.mqtt = b.mqtt;
        this.prefix = b.interfaceName + "/" + b.majorVersion + "/";
        this.agvs = Map.copyOf(b.agvs);
        this.orders = b.orders;
        this.acceptTimeout = b.acceptTimeout;
        this.silenceLimit = b.silenceLimit;
        this.qos = b.qos;
        for (Vda5050.Agv a : agvs.values()) robotByTopic.put(base(a), a.robotId());
    }

    private String base(Vda5050.Agv a) {
        return prefix + a.manufacturer() + "/" + a.serialNumber();
    }

    @Override
    public List<RobotInfo> robots() {
        List<RobotInfo> out = new ArrayList<>();
        for (Vda5050.Agv a : agvs.values()) out.add(new RobotInfo(a.robotId(), a.capabilities(), a.location()));
        return out;
    }

    @Override
    public Duration silenceLimit() {
        return silenceLimit;
    }

    @Override
    public void subscribe(Listener<JsonNode> l) {
        this.listener = l;
        mqtt.subscribe(prefix + "+/+/connection", 1, (topic, payload) -> onConnection(robotOf(topic), parse(payload)));
        mqtt.subscribe(prefix + "+/+/state", qos, (topic, payload) -> onState(robotOf(topic), parse(payload)));
    }

    private String robotOf(String topic) {
        return robotByTopic.get(topic.substring(0, topic.lastIndexOf('/')));
    }

    private static JsonNode parse(byte[] payload) {
        try {
            return Json.parse(new String(payload, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ---- to the AGV ----

    @Override
    public CompletionStage<Void> send(RobotCommand command) {
        Vda5050.Agv agv = agvs.get(command.robotId());
        if (agv == null) return CompletableFuture.failedFuture(new IllegalArgumentException("No AGV " + command.robotId()));
        return switch (command.kind()) {
            case ASSIGN -> order(agv, command);
            case CANCEL -> instant(agv, "cancelOrder", command.idempotencyKey());
            case PAUSE -> instant(agv, "startPause", command.idempotencyKey());
            case RESUME -> instant(agv, "stopPause", command.idempotencyKey());
        };
    }

    private CompletionStage<Void> order(Vda5050.Agv agv, RobotCommand c) {
        OrderMapper.Route route;
        try {
            route = orders.route(c);
        } catch (RuntimeException e) {
            // Sending it again would not help: fail the task for good.
            Listener<JsonNode> l = listener;
            if (l != null) {
                l.onTaskUpdate(agv.robotId(), new TaskUpdate(c.taskId(), TaskUpdate.Status.FAILED,
                        Json.object().put("error", "The task could not become a VDA 5050 order: " + e.getMessage())));
            }
            return CompletableFuture.completedFuture(null);
        }
        ObjectNode order = header(agv);
        order.put("orderId", c.idempotencyKey()).put("orderUpdateId", 0);
        order.set("nodes", route.nodes());
        order.set("edges", route.edges());
        Pending p = new Pending(c.idempotencyKey(), new CompletableFuture<>());
        Pending before = pending.put(agv.robotId(), p);
        if (before != null) before.accepted().completeExceptionally(new IllegalStateException("Replaced by a newer order"));
        mqtt.publish(base(agv) + "/order", bytes(order), qos, false).whenComplete((ok, err) -> {
            if (err != null) p.accepted().completeExceptionally(err);
        });
        return p.accepted().orTimeout(acceptTimeout.toMillis(), TimeUnit.MILLISECONDS)
                .whenComplete((ok, err) -> pending.remove(agv.robotId(), p));
    }

    private CompletionStage<Void> instant(Vda5050.Agv agv, String actionType, String key) {
        ObjectNode msg = header(agv);
        ArrayNode actions = msg.putArray("actions");
        actions.addObject().put("actionId", key).put("actionType", actionType).put("blockingType", "HARD").putArray("actionParameters");
        return mqtt.publish(base(agv) + "/instantActions", bytes(msg), qos, false);
    }

    private ObjectNode header(Vda5050.Agv agv) {
        return Json.object().put("headerId", headerId.incrementAndGet()).put("timestamp", Instant.now().toString())
                .put("version", Vda5050.VERSION).put("manufacturer", agv.manufacturer()).put("serialNumber", agv.serialNumber());
    }

    private static byte[] bytes(JsonNode json) {
        return Json.write(json).getBytes(StandardCharsets.UTF_8);
    }

    // ---- from the AGV ----

    private void onConnection(String robotId, JsonNode msg) {
        Listener<JsonNode> l = listener;
        if (robotId == null || msg == null || l == null) return;
        boolean online = "ONLINE".equals(msg.path("connectionState").asText());
        log.info("AGV {} is {}", robotId, msg.path("connectionState").asText());
        l.onConnection(robotId, online);
    }

    private void onState(String robotId, JsonNode state) {
        Listener<JsonNode> l = listener;
        if (robotId == null || state == null || !state.isObject() || l == null) return;
        l.onReport(robotId, state);
        String orderId = state.path("orderId").asText("");
        if (orderId.isEmpty()) return;
        Pending p = pending.get(robotId);
        if (p != null && p.orderId().equals(orderId)) p.accepted().complete(null);
        if (orderId.equals(closed.get(robotId))) return;
        String taskId = taskOf(orderId);
        if (taskId == null) return;   // an order this connector did not send

        ArrayNode failed = Json.array();
        boolean allFinished = true;
        ArrayNode results = Json.array();
        for (JsonNode a : state.path("actionStates")) {
            String status = a.path("actionStatus").asText();
            if ("FAILED".equals(status)) failed.add(a);
            if (!"FINISHED".equals(status)) allFinished = false;
            else if (a.hasNonNull("resultDescription")) {
                results.addObject().put("actionId", a.path("actionId").asText()).put("result", a.path("resultDescription").asText());
            }
        }
        TaskUpdate update = null;
        if (!failed.isEmpty() || Vda5050.hasFatal(state)) {
            ObjectNode detail = Json.object();
            if (!failed.isEmpty()) detail.set("failedActions", failed);
            if (Vda5050.hasFatal(state)) detail.set("errors", state.path("errors"));
            update = new TaskUpdate(taskId, TaskUpdate.Status.FAULT, detail);
        } else if (state.path("nodeStates").isEmpty() && state.path("edgeStates").isEmpty()
                && !state.path("driving").asBoolean(false) && allFinished) {
            ObjectNode detail = Json.object().put("orderId", orderId).put("lastNodeId", state.path("lastNodeId").asText(""));
            if (!results.isEmpty()) detail.set("actionResults", results);
            update = new TaskUpdate(taskId, TaskUpdate.Status.DONE, detail);
        }
        if (update != null) {
            l.onTaskUpdate(robotId, update).whenComplete((ok, err) -> {
                // Recorded, or nothing to record: stop reporting this order. On an error the next state tries again.
                if (err == null) closed.put(robotId, orderId);
            });
            return;
        }
        String node = state.path("lastNodeId").asText("");
        if (!node.isEmpty() && !(orderId + "|" + node).equals(lastNode.put(robotId, orderId + "|" + node))) {
            l.onTaskUpdate(robotId, new TaskUpdate(taskId, TaskUpdate.Status.MILESTONE, Json.object().put("lastNodeId", node)
                    .put("lastNodeSequenceId", state.path("lastNodeSequenceId").asInt(0))));
        }
    }

    /** The task id inside an order id, which is the command's idempotency key: {@code <taskId>/a<attempt>}. */
    static String taskOf(String orderId) {
        int i = orderId.lastIndexOf("/a");
        if (i <= 0) return null;
        for (int k = i + 2; k < orderId.length(); k++) if (!Character.isDigit(orderId.charAt(k))) return null;
        return i + 2 == orderId.length() ? null : orderId.substring(0, i);
    }
}
