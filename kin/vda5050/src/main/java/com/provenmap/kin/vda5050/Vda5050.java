package com.provenmap.kin.vda5050;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.participant.Capability;
import com.provenmap.kin.robot.RobotType;
import com.provenmap.kin.robot.TaskUpdate;

import java.util.List;
import java.util.Optional;

/** The robot type for VDA 5050 AGVs, and how an AGV is named. */
public final class Vda5050 {

    private Vda5050() {}

    /** The protocol version written into every message header. */
    public static final String VERSION = "2.0.0";

    /**
     * One AGV. {@code robotId} is its id in Kin; {@code manufacturer} and {@code serialNumber} are the two topic
     * levels VDA 5050 names it by.
     */
    public record Agv(String robotId, String manufacturer, String serialNumber, List<Capability> capabilities,
                      String location) {
        public Agv {
            capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
        }

        public static Agv of(String robotId, String manufacturer, String serialNumber, String... capabilities) {
            return new Agv(robotId, manufacturer, serialNumber, List.of(capabilities).stream().map(Capability::of).toList(), null);
        }
    }

    /** The fields of a VDA 5050 state message that are kept as the robot's state. */
    static final List<String> KEPT = List.of("orderId", "orderUpdateId", "lastNodeId", "lastNodeSequenceId", "driving",
            "paused", "operatingMode", "agvPosition", "velocity", "batteryState", "errors", "safetyState", "timestamp");

    /**
     * A robot type whose state is the latest VDA 5050 state message, cut down to position, battery, operating
     * mode, the order in hand and errors. An AGV takes a task only in operating mode {@code AUTOMATIC} or
     * {@code SEMIAUTOMATIC} (or before it has reported one) and with no {@code FATAL} error.
     */
    public static RobotType<JsonNode, JsonNode> type(String name) {
        return new RobotType<>() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public Class<JsonNode> stateClass() {
                return JsonNode.class;
            }

            @Override
            public Class<JsonNode> reportClass() {
                return JsonNode.class;
            }

            @Override
            public JsonNode initialState() {
                return Json.object();
            }

            @Override
            public JsonNode apply(JsonNode state, JsonNode report) {
                ObjectNode next = Json.object();
                if (report != null) for (String f : KEPT) if (report.has(f)) next.set(f, report.get(f));
                return next;
            }

            @Override
            public Optional<TaskUpdate> taskUpdate(JsonNode report) {
                // The connector reads the order's progress itself and sends task updates as their own message.
                return Optional.empty();
            }

            @Override
            public boolean canTake(JsonNode state, String capability, JsonNode input) {
                String mode = state.path("operatingMode").asText("");
                if (!mode.isEmpty() && !mode.equals("AUTOMATIC") && !mode.equals("SEMIAUTOMATIC")) return false;
                return !hasFatal(state);
            }
        };
    }

    static boolean hasFatal(JsonNode state) {
        for (JsonNode e : state.path("errors")) if ("FATAL".equals(e.path("errorLevel").asText())) return true;
        return false;
    }
}
