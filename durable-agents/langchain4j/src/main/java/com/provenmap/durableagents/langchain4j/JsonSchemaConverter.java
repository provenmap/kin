package com.provenmap.durableagents.langchain4j;

import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNullSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns the JSON Schema of a tool or an output type into LangChain4j's schema elements. Covers the keywords tool
 * schemas use: type (also as a list), properties, required, items, enum, anyOf/oneOf, description and
 * additionalProperties. Other keywords are dropped; the runtime still validates against the full schema.
 */
final class JsonSchemaConverter {

    private JsonSchemaConverter() {}

    static JsonObjectSchema toObjectSchema(JsonNode schema) {
        JsonSchemaElement e = toElement(schema);
        if (e instanceof JsonObjectSchema o) return o;
        return JsonObjectSchema.builder().build();
    }

    static JsonSchemaElement toElement(JsonNode s) {
        if (s == null || s.isNull() || s.isMissingNode() || !s.isObject()) return JsonObjectSchema.builder().build();
        String description = s.path("description").asText(null);
        if (s.has("enum")) {
            List<String> values = new ArrayList<>();
            s.get("enum").forEach(v -> values.add(v.asText()));
            return JsonEnumSchema.builder().description(description).enumValues(values).build();
        }
        JsonNode anyOf = s.has("anyOf") ? s.get("anyOf") : s.get("oneOf");
        if (anyOf != null && anyOf.isArray()) {
            List<JsonSchemaElement> options = new ArrayList<>();
            anyOf.forEach(o -> options.add(toElement(o)));
            return JsonAnyOfSchema.builder().description(description).anyOf(options).build();
        }
        JsonNode type = s.get("type");
        if (type != null && type.isArray()) {
            List<JsonSchemaElement> options = new ArrayList<>();
            for (JsonNode t : type) {
                com.fasterxml.jackson.databind.node.ObjectNode copy = s.deepCopy();
                copy.put("type", t.asText());
                options.add(toElement(copy));
            }
            return options.size() == 1 ? options.get(0) : JsonAnyOfSchema.builder().description(description).anyOf(options).build();
        }
        String t = type == null ? (s.has("properties") ? "object" : s.has("items") ? "array" : "string") : type.asText();
        return switch (t) {
            case "object" -> {
                JsonObjectSchema.Builder b = JsonObjectSchema.builder().description(description);
                JsonNode props = s.path("properties");
                props.fieldNames().forEachRemaining(name -> b.addProperty(name, toElement(props.get(name))));
                if (s.has("required")) {
                    List<String> req = new ArrayList<>();
                    s.get("required").forEach(r -> req.add(r.asText()));
                    b.required(req);
                }
                if (s.has("additionalProperties") && s.get("additionalProperties").isBoolean()) {
                    b.additionalProperties(s.get("additionalProperties").booleanValue());
                }
                yield b.build();
            }
            case "array" -> JsonArraySchema.builder().description(description).items(toElement(s.get("items"))).build();
            case "integer" -> JsonIntegerSchema.builder().description(description).build();
            case "number" -> JsonNumberSchema.builder().description(description).build();
            case "boolean" -> JsonBooleanSchema.builder().description(description).build();
            case "null" -> new JsonNullSchema();
            default -> JsonStringSchema.builder().description(description).build();
        };
    }
}
