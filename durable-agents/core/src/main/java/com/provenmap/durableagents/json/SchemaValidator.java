package com.provenmap.durableagents.json;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Validates JSON documents against JSON Schema (2020-12), caching compiled schemas. */
public final class SchemaValidator {

    private static final JsonSchemaFactory FACTORY = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
    private static final Map<String, JsonSchema> CACHE = new ConcurrentHashMap<>();

    private SchemaValidator() {}

    /** Returns the validation errors; empty when the document is valid or the schema is null. */
    public static List<String> validate(JsonNode schema, JsonNode document) {
        if (schema == null || schema.isNull() || schema.isMissingNode()) return List.of();
        JsonSchema compiled = CACHE.computeIfAbsent(Json.canonical(schema), k -> FACTORY.getSchema(schema));
        Set<ValidationMessage> errors = compiled.validate(document);
        return errors.stream().map(ValidationMessage::getMessage).sorted().toList();
    }

    /** Checks that a schema compiles. Returns an error message or null. */
    public static String checkSchema(JsonNode schema) {
        try {
            FACTORY.getSchema(schema);
            return null;
        } catch (RuntimeException e) {
            return e.getMessage();
        }
    }
}
