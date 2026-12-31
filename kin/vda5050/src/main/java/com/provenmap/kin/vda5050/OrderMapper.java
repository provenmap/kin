package com.provenmap.kin.vda5050;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.kin.json.Json;
import com.provenmap.kin.robot.RobotCommand;

/**
 * Turns a task into the {@code nodes} and {@code edges} of a VDA 5050 order. The connector adds the header,
 * {@code orderId} and {@code orderUpdateId}.
 */
@FunctionalInterface
public interface OrderMapper {

    /** The route of an order. */
    record Route(ArrayNode nodes, ArrayNode edges) {}

    /**
     * @throws IllegalArgumentException when the task's input cannot become an order; the task then fails with
     *                                  {@code ROBOT_FAILED} and is not sent
     */
    Route route(RobotCommand assign);

    /**
     * Reads the route from the task's input. Either {@code nodes} (and optionally {@code edges}) in VDA 5050 form,
     * passed through with {@code sequenceId}, {@code released} and empty {@code actions} filled in where missing;
     * or one destination: {@code nodeId}, optionally {@code actions} and a {@code nodePosition}.
     */
    static OrderMapper fromInput() {
        return assign -> {
            JsonNode in = assign.input() == null ? Json.object() : assign.input();
            ArrayNode nodes = Json.array();
            ArrayNode edges = Json.array();
            if (in.path("nodes").isArray() && !in.path("nodes").isEmpty()) {
                int seq = 0;
                for (JsonNode n : in.path("nodes")) {
                    if (!n.isObject() || !n.hasNonNull("nodeId")) throw new IllegalArgumentException("Every node needs a nodeId");
                    ObjectNode node = ((ObjectNode) n).deepCopy();
                    if (!node.has("sequenceId")) node.put("sequenceId", seq);
                    if (!node.has("released")) node.put("released", true);
                    if (!node.has("actions")) node.putArray("actions");
                    nodes.add(node);
                    seq += 2;
                }
                seq = 1;
                for (JsonNode e : in.path("edges")) {
                    if (!e.isObject() || !e.hasNonNull("edgeId")) throw new IllegalArgumentException("Every edge needs an edgeId");
                    ObjectNode edge = ((ObjectNode) e).deepCopy();
                    if (!edge.has("sequenceId")) edge.put("sequenceId", seq);
                    if (!edge.has("released")) edge.put("released", true);
                    if (!edge.has("actions")) edge.putArray("actions");
                    edges.add(edge);
                    seq += 2;
                }
            } else if (in.hasNonNull("nodeId")) {
                ObjectNode node = nodes.addObject().put("nodeId", in.get("nodeId").asText()).put("sequenceId", 0).put("released", true);
                if (in.has("nodePosition")) node.set("nodePosition", in.get("nodePosition"));
                node.set("actions", in.path("actions").isArray() ? in.get("actions") : Json.array());
            } else {
                throw new IllegalArgumentException("The task input needs nodes or a nodeId to become a VDA 5050 order");
            }
            return new Route(nodes, edges);
        };
    }
}
