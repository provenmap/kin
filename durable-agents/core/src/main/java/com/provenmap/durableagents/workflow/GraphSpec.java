package com.provenmap.durableagents.workflow;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.internal.JsonSerializable;

import java.util.List;
import java.util.Optional;

/**
 * A workflow as a versioned JSON graph spec. The schema is public ({@code graph-spec.schema.json} in this
 * module's resources), so any builder UI or code generator can produce it.
 *
 * @param version assigned by the spec store when published; ignored on input
 * @param ui      free-form data for builder UIs (positions, colours); ignored by the engine
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record GraphSpec(String schemaVersion, String id, Integer version, String name, String description,
                        JsonNode inputSchema, JsonNode stateSchema, String start, List<NodeSpec> nodes, JsonNode ui)
        implements JsonSerializable {

    public static final String SCHEMA_VERSION = "1";

    public GraphSpec {
        nodes = nodes == null ? List.of() : List.copyOf(nodes);
    }

    public Optional<NodeSpec> node(String nodeId) {
        for (NodeSpec n : nodes) if (n.id().equals(nodeId)) return Optional.of(n);
        return Optional.empty();
    }

    public GraphSpec withVersion(int v) {
        return new GraphSpec(schemaVersion, id, v, name, description, inputSchema, stateSchema, start, nodes, ui);
    }
}
