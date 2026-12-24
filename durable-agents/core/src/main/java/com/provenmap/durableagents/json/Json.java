package com.provenmap.durableagents.json;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Shared JSON helpers: one configured mapper, canonical form and hashing. */
public final class Json {

    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .addModules(javaModules())
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build();

    private static final ObjectMapper CANONICAL = JsonMapper.builder()
            .addModules(javaModules())
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(com.fasterxml.jackson.databind.MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .build();

    private Json() {}

    /** The Java modules only: the Scala module that Pekko brings would turn untyped values into Scala maps. */
    private static java.util.List<com.fasterxml.jackson.databind.Module> javaModules() {
        return java.util.List.of(new com.fasterxml.jackson.datatype.jdk8.Jdk8Module(),
                new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule(),
                new com.fasterxml.jackson.module.paramnames.ParameterNamesModule());
    }

    public static ObjectMapper mapper() {
        return MAPPER;
    }

    /**
     * Java null for a missing or JSON-null node. A {@code JsonNode} field that was null comes back from Jackson as a
     * JSON null node after the message or event crosses a node or the journal, so compare through this.
     */
    public static JsonNode orNull(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode() ? null : node;
    }

    public static ObjectNode object() {
        return JsonNodeFactory.instance.objectNode();
    }

    public static ArrayNode array() {
        return JsonNodeFactory.instance.arrayNode();
    }

    public static JsonNode text(String s) {
        return s == null ? NullNode.getInstance() : TextNode.valueOf(s);
    }

    public static JsonNode parse(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Not valid JSON: " + e.getOriginalMessage(), e);
        }
    }

    /** Parses model output that may wrap JSON in a Markdown code fence. Returns null if it is not JSON. */
    public static JsonNode parseLenient(String text) {
        if (text == null) return null;
        String t = text.strip();
        if (t.startsWith("```")) {
            int firstNewline = t.indexOf('\n');
            int lastFence = t.lastIndexOf("```");
            if (firstNewline > 0 && lastFence > firstNewline) {
                t = t.substring(firstNewline + 1, lastFence).strip();
            }
        }
        if (!(t.startsWith("{") || t.startsWith("["))) return null;
        try {
            return MAPPER.readTree(t);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    public static JsonNode toJson(Object value) {
        if (value == null) return NullNode.getInstance();
        if (value instanceof JsonNode n) return n;
        return MAPPER.valueToTree(value);
    }

    public static <T> T fromJson(JsonNode node, Class<T> type) {
        try {
            return MAPPER.treeToValue(node, type);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Cannot read " + type.getSimpleName() + ": " + e.getOriginalMessage(), e);
        }
    }

    public static <T> T convert(Object value, Class<T> type) {
        return MAPPER.convertValue(value, type);
    }

    public static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    public static String pretty(Object value) {
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** JSON with object keys sorted, so equal documents have equal text. */
    public static String canonical(JsonNode node) {
        try {
            Object plain = CANONICAL.treeToValue(node, Object.class);
            return CANONICAL.writeValueAsString(plain);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** SHA-256 of the canonical form, as lowercase hex. */
    public static String hash(JsonNode node) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(canonical(node).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static boolean sameContent(JsonNode a, JsonNode b) {
        if (a == null || b == null) return a == b;
        return canonical(a).equals(canonical(b));
    }

    /** Reads a dot path such as {@code order.total}. Returns a missing node if absent. */
    public static JsonNode at(JsonNode root, String dotPath) {
        if (dotPath == null || dotPath.isBlank()) return root;
        JsonNode cur = root;
        for (String part : dotPath.split("\\.")) {
            if (cur == null) return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
            cur = cur.path(part);
        }
        return cur;
    }

    /** Returns a copy of {@code root} with {@code value} written at {@code dotPath}, creating objects on the way. */
    public static ObjectNode withValueAt(JsonNode root, String dotPath, JsonNode value) {
        ObjectNode copy = root != null && root.isObject() ? ((ObjectNode) root).deepCopy() : object();
        String[] parts = dotPath.split("\\.");
        ObjectNode cur = copy;
        for (int i = 0; i < parts.length - 1; i++) {
            JsonNode next = cur.get(parts[i]);
            if (next == null || !next.isObject()) {
                ObjectNode created = object();
                cur.set(parts[i], created);
                cur = created;
            } else {
                cur = (ObjectNode) next;
            }
        }
        cur.set(parts[parts.length - 1], value == null ? NullNode.getInstance() : value);
        return copy;
    }

    /** Returns a copy of {@code root} without the field at {@code dotPath}; unchanged if it is absent. */
    public static JsonNode withoutValueAt(JsonNode root, String dotPath) {
        if (root == null || !root.isObject()) return root;
        ObjectNode copy = ((ObjectNode) root).deepCopy();
        String[] parts = dotPath.split("\\.");
        JsonNode cur = copy;
        for (int i = 0; i < parts.length - 1; i++) {
            cur = cur.get(parts[i]);
            if (cur == null || !cur.isObject()) return copy;
        }
        ((ObjectNode) cur).remove(parts[parts.length - 1]);
        return copy;
    }

    /** Replaces {@code {{settings.name}}} in {@code text} with values from {@code settings}; unknown names stay. */
    public static String renderSettings(String text, JsonNode settings) {
        if (text == null || settings == null || !text.contains("{{")) return text;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{\\{\\s*settings\\.([A-Za-z0-9_.]+)\\s*}}").matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            JsonNode v = at(settings, m.group(1));
            String rep = v == null || v.isMissingNode() || v.isNull() ? m.group(0) : v.isTextual() ? v.asText() : v.toString();
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(rep));
        }
        m.appendTail(out);
        return out.toString();
    }
}
