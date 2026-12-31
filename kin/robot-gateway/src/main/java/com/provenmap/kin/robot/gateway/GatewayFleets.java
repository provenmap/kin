package com.provenmap.kin.robot.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.robot.RobotType;
import com.provenmap.kin.robot.TaskUpdate;

import java.util.Optional;
import java.util.function.BiPredicate;

/** Robot types for fleets that connect through the gateway, where the application has no classes for their reports. */
public final class GatewayFleets {

    private GatewayFleets() {}

    /**
     * A robot type whose state and reports are plain JSON. The state is one JSON object; each report's fields
     * replace the same fields of the state. Every robot can take every task it has the capability for.
     */
    public static RobotType<JsonNode, JsonNode> json(String name) {
        return json(name, (state, capability) -> true);
    }

    /**
     * As {@link #json(String)}, with a rule for whether a robot in this state can take a task with this
     * capability, such as a battery floor.
     */
    public static RobotType<JsonNode, JsonNode> json(String name, BiPredicate<JsonNode, String> canTake) {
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
                ObjectNode next = state != null && state.isObject() ? ((ObjectNode) state).deepCopy() : Json.object();
                if (report != null && report.isObject()) next.setAll((ObjectNode) report);
                return next;
            }

            @Override
            public Optional<TaskUpdate> taskUpdate(JsonNode report) {
                return Optional.empty();
            }

            @Override
            public boolean canTake(JsonNode state, String capability, JsonNode input) {
                return canTake.test(state, capability);
            }
        };
    }
}
