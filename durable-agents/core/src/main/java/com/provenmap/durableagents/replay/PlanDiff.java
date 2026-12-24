package com.provenmap.durableagents.replay;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.internal.JsonSerializable;
import com.provenmap.durableagents.json.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The differences between two plans: steps added and removed, steps whose tool, agent, input or next step changed,
 * and whether the order of the steps changed. Used to compare the plan a planner recorded with the plan a new model
 * or prompt writes in replay. Replay never runs a plan's tools, so a different plan is reported, not executed.
 */
public record PlanDiff(List<String> added, List<String> removed, List<String> changed, boolean reordered)
        implements JsonSerializable {

    public boolean same() {
        return added.isEmpty() && removed.isEmpty() && changed.isEmpty() && !reordered;
    }

    /** Compares two plans, each a {@code {start, nodes}} object or a model answer whose text is one. */
    public static PlanDiff of(JsonNode recorded, JsonNode replayed) {
        Map<String, JsonNode> a = nodes(recorded);
        Map<String, JsonNode> b = nodes(replayed);
        List<String> added = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        List<String> changed = new ArrayList<>();
        for (String id : a.keySet()) if (!b.containsKey(id)) removed.add(id + " (" + what(a.get(id)) + ")");
        for (String id : b.keySet()) if (!a.containsKey(id)) added.add(id + " (" + what(b.get(id)) + ")");
        for (String id : a.keySet()) {
            if (!b.containsKey(id)) continue;
            JsonNode x = a.get(id), y = b.get(id);
            for (String f : List.of("type", "tool", "agent", "system", "event", "input", "next", "otherwise", "result")) {
                String vx = x.path(f).isMissingNode() ? null : x.path(f).asText();
                String vy = y.path(f).isMissingNode() ? null : y.path(f).asText();
                if (!Objects.equals(vx, vy)) changed.add(id + "." + f + ": " + vx + " -> " + vy);
            }
        }
        List<String> orderA = new ArrayList<>(a.keySet());
        List<String> orderB = new ArrayList<>(b.keySet());
        orderA.retainAll(b.keySet());
        orderB.retainAll(a.keySet());
        return new PlanDiff(added, removed, changed, !orderA.equals(orderB));
    }

    private static String what(JsonNode n) {
        String type = n.path("type").asText();
        if (n.has("tool")) return type + " " + n.get("tool").asText();
        if (n.has("agent")) return type + " " + n.get("agent").asText();
        return type;
    }

    private static Map<String, JsonNode> nodes(JsonNode plan) {
        JsonNode p = plan;
        if (p != null && p.has("text") && !p.has("nodes")) p = Json.parseLenient(p.get("text").asText());
        if (p != null && p.isTextual()) p = Json.parseLenient(p.asText());
        Map<String, JsonNode> out = new LinkedHashMap<>();
        if (p == null || !p.path("nodes").isArray()) return out;
        for (JsonNode n : p.get("nodes")) out.put(n.path("id").asText(), n);
        return out;
    }
}
