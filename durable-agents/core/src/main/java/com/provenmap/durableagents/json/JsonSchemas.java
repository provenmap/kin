package com.provenmap.durableagents.json;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Builds JSON Schemas from Java types: primitives, strings, enums, records, lists and maps. */
public final class JsonSchemas {

    private JsonSchemas() {}

    public static ObjectNode forType(Type type) {
        if (type instanceof Class<?> c) return forClass(c);
        if (type instanceof ParameterizedType p) {
            Class<?> raw = (Class<?>) p.getRawType();
            if (Collection.class.isAssignableFrom(raw)) {
                ObjectNode s = Json.object().put("type", "array");
                s.set("items", forType(p.getActualTypeArguments()[0]));
                return s;
            }
            if (Map.class.isAssignableFrom(raw)) {
                ObjectNode s = Json.object().put("type", "object");
                s.set("additionalProperties", forType(p.getActualTypeArguments()[1]));
                return s;
            }
            if (Optional.class.equals(raw)) return forType(p.getActualTypeArguments()[0]);
            return forClass(raw);
        }
        if (type instanceof GenericArrayType g) {
            ObjectNode s = Json.object().put("type", "array");
            s.set("items", forType(g.getGenericComponentType()));
            return s;
        }
        return Json.object();
    }

    private static ObjectNode forClass(Class<?> c) {
        if (c == String.class || c == char.class || c == Character.class || c == UUID.class) return Json.object().put("type", "string");
        if (c == Instant.class) return Json.object().put("type", "string").put("format", "date-time");
        if (c == LocalDate.class) return Json.object().put("type", "string").put("format", "date");
        if (c == boolean.class || c == Boolean.class) return Json.object().put("type", "boolean");
        if (c == int.class || c == Integer.class || c == long.class || c == Long.class
                || c == short.class || c == Short.class || c == BigInteger.class) return Json.object().put("type", "integer");
        if (c == double.class || c == Double.class || c == float.class || c == Float.class
                || c == BigDecimal.class) return Json.object().put("type", "number");
        if (JsonNode.class.isAssignableFrom(c)) return Json.object();
        if (c.isEnum()) {
            ObjectNode s = Json.object().put("type", "string");
            ArrayNode values = s.putArray("enum");
            for (Object v : c.getEnumConstants()) values.add(((Enum<?>) v).name());
            return s;
        }
        if (c.isArray()) {
            ObjectNode s = Json.object().put("type", "array");
            s.set("items", forClass(c.getComponentType()));
            return s;
        }
        if (c.isRecord()) {
            ObjectNode s = Json.object().put("type", "object");
            ObjectNode props = s.putObject("properties");
            ArrayNode required = s.putArray("required");
            for (RecordComponent rc : c.getRecordComponents()) {
                ObjectNode p = forType(rc.getGenericType());
                Description d = rc.getAnnotation(Description.class);
                if (d != null) p.put("description", d.value());
                props.set(rc.getName(), p);
                if (!(rc.getType() == Optional.class || rc.isAnnotationPresent(OptionalField.class))) {
                    required.add(rc.getName());
                }
            }
            s.put("additionalProperties", false);
            return s;
        }
        return Json.object().put("type", "object");
    }
}
