package com.provenmap.durableagents.workflow;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.provenmap.durableagents.json.Json;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;

/** Reads graph specs from JSON, refusing unknown fields so typos are caught. */
public final class GraphSpecs {

    private static final ObjectMapper STRICT = Json.mapper().copy()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private GraphSpecs() {}

    public static GraphSpec parse(String json) {
        return parse(Json.parse(json));
    }

    public static GraphSpec parse(JsonNode json) {
        try {
            return STRICT.treeToValue(json, GraphSpec.class);
        } catch (UnrecognizedPropertyException e) {
            throw new IllegalArgumentException("Unknown field \"" + e.getPropertyName() + "\" at "
                    + e.getPathReference(), e);
        } catch (IOException e) {
            throw new IllegalArgumentException("Not a valid graph spec: " + e.getMessage(), e);
        }
    }

    public static GraphSpec fromResource(String path) {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new IllegalArgumentException("No resource " + path);
            return parse(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static JsonNode toJson(GraphSpec spec) {
        return Json.toJson(spec);
    }

    /** The public JSON Schema of graph specs, schema version {@value GraphSpec#SCHEMA_VERSION}. */
    public static JsonNode schema() {
        try (InputStream in = GraphSpecs.class.getResourceAsStream("/com/provenmap/durableagents/graph-spec.schema.json")) {
            return Json.mapper().readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
