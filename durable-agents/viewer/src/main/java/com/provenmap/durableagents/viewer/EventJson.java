package com.provenmap.durableagents.viewer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.json.Json;

import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.time.temporal.TemporalAccessor;
import java.util.Collection;
import java.util.Map;

/**
 * Journal events as JSON for the page. Events are records of ids, names, counts, costs and times (payload text lives
 * in the payload store and is not shown); anything that is not plain data, such as an actor reference, is left out.
 */
final class EventJson {

    private EventJson() {}

    static ObjectNode event(Object e) {
        ObjectNode o = Json.object().put("type", e.getClass().getSimpleName());
        if (e instanceof Record r) o.setAll((ObjectNode) value(r, 0));
        return o;
    }

    static JsonNode value(Object v, int depth) {
        if (v == null) return Json.mapper().nullNode();
        if (depth > 6) return Json.text(String.valueOf(v));
        if (v instanceof JsonNode j) return j;
        if (v instanceof String s) return Json.text(s);
        if (v instanceof Boolean b) return Json.mapper().getNodeFactory().booleanNode(b);
        if (v instanceof Integer || v instanceof Long || v instanceof Short) {
            return Json.mapper().getNodeFactory().numberNode(((Number) v).longValue());
        }
        if (v instanceof BigDecimal d) return Json.mapper().getNodeFactory().numberNode(d);
        if (v instanceof Number n) return Json.mapper().getNodeFactory().numberNode(n.doubleValue());
        if (v instanceof Enum<?> en) return Json.text(en.name());
        if (v instanceof TemporalAccessor || v instanceof java.time.Duration) return Json.text(v.toString());
        if (v instanceof Collection<?> c) {
            ArrayNode a = Json.mapper().createArrayNode();
            for (Object x : c) a.add(value(x, depth + 1));
            return a;
        }
        if (v instanceof Map<?, ?> m) {
            ObjectNode o = Json.object();
            m.forEach((k, x) -> o.set(String.valueOf(k), value(x, depth + 1)));
            return o;
        }
        if (v instanceof Record r) {
            ObjectNode o = Json.object();
            for (RecordComponent c : r.getClass().getRecordComponents()) {
                try {
                    Object x = c.getAccessor().invoke(r);
                    if (isPlain(x)) o.set(c.getName(), value(x, depth + 1));
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // Leave the field out.
                }
            }
            return o;
        }
        return Json.mapper().nullNode();
    }

    private static boolean isPlain(Object x) {
        if (x == null) return true;
        String pkg = x.getClass().getPackageName();
        return !(pkg.startsWith("org.apache.pekko") || pkg.startsWith("scala"));
    }
}
