package com.provenmap.durableagents.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.json.Json;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns a planner's answer into a graph spec the engine can run, for a plan node.
 *
 * <ol>
 *   <li>Checks the plan rules: only the node types, tools, agents, external systems, events and workflows the node
 *       allows; at most {@code limits.maxSteps} nodes; no plan inside a plan; every node reachable.</li>
 *   <li>Adds the guardrails the node's {@code allow.tools} require, whatever the plan says: a person's approval
 *       before each tool with an approval rule (asked only when the rule's {@code when} holds for the call's
 *       arguments), and the undo step for each tool with {@code compensate}.</li>
 *   <li>Runs {@link SpecValidator} on the result.</li>
 * </ol>
 *
 * The planner cannot remove or reorder the guardrails: they are added after it answers, and every edge into a
 * guarded tool is moved to its approval.
 */
public final class PlanCompiler {

    /** The node types a plan may use when the node does not list them. */
    public static final List<String> DEFAULT_TYPES = List.of("tool", "agent", "decision", "human", "external", "event",
            "timer", "parallel", "join", "end", "fail");

    /** @param spec the graph spec to run, or null when {@code errors} is not empty */
    public record Result(JsonNode spec, List<String> errors, List<String> guardrails) {
        public boolean ok() {
            return errors.isEmpty();
        }
    }

    private final SpecValidator validator;

    public PlanCompiler(SpecValidator validator) {
        this.validator = validator;
    }

    /** The output schema the planner is given: a graph spec restricted to what the node allows. */
    public static JsonNode plannerSchema(NodeSpec planNode) {
        NodeSpec.PlanAllow allow = planNode.allow();
        ObjectNode node = Json.object().put("type", "object");
        ArrayNode required = node.putArray("required");
        required.add("id").add("type");
        ObjectNode props = node.putObject("properties");
        props.putObject("id").put("type", "string").put("pattern", "^[A-Za-z0-9-]+$");
        ArrayNode types = props.putObject("type").putArray("enum");
        for (String t : allowedTypes(allow)) types.add(t);
        enumOrString(props, "tool", allow.tools() == null ? null : allow.tools().stream().map(NodeSpec.PlanTool::tool).toList());
        enumOrString(props, "agent", allow.agents());
        enumOrString(props, "system", allow.external());
        enumOrString(props, "event", allow.events());
        enumOrString(props, "workflow", allow.workflows());
        for (String f : List.of("name", "input", "next", "otherwise", "join", "result", "reason", "duration", "correlation",
                "role", "title", "timeout", "output")) {
            props.putObject(f).put("type", "string");
        }
        ObjectNode branch = Json.object().put("type", "object");
        branch.putArray("required").add("when").add("next");
        branch.putObject("properties").set("when", Json.object().put("type", "string"));
        ((ObjectNode) branch.get("properties")).set("next", Json.object().put("type", "string"));
        props.putObject("branches").put("type", "array").set("items", branch);
        props.putObject("paths").put("type", "array").set("items", Json.object().put("type", "string"));
        ObjectNode schema = Json.object().put("type", "object");
        schema.putArray("required").add("start").add("nodes");
        ObjectNode sp = schema.putObject("properties");
        sp.putObject("start").put("type", "string");
        sp.putObject("nodes").put("type", "array").put("minItems", 1)
                .put("maxItems", planNode.limits() == null ? 12 : planNode.limits().steps()).set("items", node);
        return schema;
    }

    private static void enumOrString(ObjectNode props, String field, List<String> values) {
        ObjectNode p = props.putObject(field).put("type", "string");
        if (values != null && !values.isEmpty()) {
            ArrayNode e = p.putArray("enum");
            for (String v : values) e.add(v);
        }
    }

    static List<String> allowedTypes(NodeSpec.PlanAllow allow) {
        List<String> types = allow == null || allow.nodeTypes() == null ? DEFAULT_TYPES : allow.nodeTypes();
        return types.stream().filter(t -> !"plan".equals(t)).toList();
    }

    /** Checks a plan, adds the guardrails, and returns the spec to run, or the errors to send back to the planner. */
    public Result compile(String specId, NodeSpec planNode, JsonNode plan) {
        List<String> errors = new ArrayList<>();
        if (plan != null && plan.isTextual()) plan = Json.parseLenient(plan.asText());
        if (plan == null || !plan.isObject() || !plan.path("nodes").isArray() || !plan.path("start").isTextual()) {
            return new Result(null, List.of("A plan is an object with \"start\" (a node id) and \"nodes\" (a list)"), List.of());
        }
        NodeSpec.PlanAllow allow = planNode.allow();
        Set<String> types = new LinkedHashSet<>(allowedTypes(allow));
        Map<String, NodeSpec.PlanTool> tools = new HashMap<>();
        if (allow.tools() != null) for (NodeSpec.PlanTool t : allow.tools()) tools.put(t.tool(), t);
        int maxSteps = planNode.limits() == null ? 12 : planNode.limits().steps();
        ArrayNode nodes = (ArrayNode) plan.get("nodes").deepCopy();
        if (nodes.size() > maxSteps) errors.add("The plan has " + nodes.size() + " steps; at most " + maxSteps + " are allowed");
        for (JsonNode n : nodes) {
            String id = n.path("id").asText("?");
            String type = n.path("type").asText("");
            if (id.contains("__")) errors.add(id + ": node ids may not contain \"__\"");
            if ("plan".equals(type)) errors.add(id + ": a plan cannot contain a plan node");
            else if (!types.contains(type)) errors.add(id + ": node type " + type + " is not allowed here; allowed: " + types);
            if (n.has("tool") && !tools.containsKey(n.get("tool").asText())) {
                errors.add(id + ": tool " + n.get("tool").asText() + " is not allowed; allowed: " + tools.keySet());
            }
            check(errors, id, n, "agent", allow.agents());
            check(errors, id, n, "system", allow.external());
            check(errors, id, n, "event", allow.events());
            check(errors, id, n, "workflow", allow.workflows());
            if (n.has("compensate")) errors.add(id + ": a plan cannot set compensate; the engine adds it from the allowed tools");
        }
        if (!errors.isEmpty()) return new Result(null, errors, List.of());

        String start = plan.get("start").asText();
        List<String> guardrails = new ArrayList<>();
        ArrayNode extra = Json.array();
        Map<String, String> redirect = new HashMap<>();
        for (JsonNode jn : nodes) {
            ObjectNode n = (ObjectNode) jn;
            if (!"tool".equals(n.path("type").asText())) continue;
            String id = n.get("id").asText();
            NodeSpec.PlanTool rule = tools.get(n.get("tool").asText());
            if (rule.compensate() != null) {
                String undo = id + "__undo";
                n.put("compensate", undo);
                ObjectNode u = Json.object().put("id", undo).put("type", "tool").put("tool", rule.compensate())
                        .put("name", "Undo " + n.get("tool").asText());
                if (n.has("input")) u.put("input", n.get("input").asText());
                extra.add(u);
                guardrails.add(id + ": undo with " + rule.compensate() + " if the plan later fails");
            }
            if (rule.approval() != null) {
                String approve = id + "__approve";
                String check = id + "__check";
                String rejected = id + "__rejected";
                String entry = approve;
                if (rule.approval().when() != null && !rule.approval().when().isBlank()) {
                    String gate = id + "__gate";
                    String args = n.has("input") ? n.get("input").asText() : "state";
                    ObjectNode g = Json.object().put("id", gate).put("type", "decision").put("name", "Needs approval?");
                    g.putArray("branches").add(Json.object()
                            .put("when", "( $a := {'args': (" + args + ")}; $a.(" + rule.approval().when() + ") )")
                            .put("next", approve));
                    g.put("otherwise", id);
                    extra.add(g);
                    entry = gate;
                }
                ObjectNode a = Json.object().put("id", approve).put("type", "human").put("role", rule.approval().role())
                        .put("title", "Approve " + n.get("tool").asText()).put("next", check);
                if (n.has("input")) a.put("input", n.get("input").asText());
                extra.add(a);
                ObjectNode c = Json.object().put("id", check).put("type", "decision").put("name", "Approved?");
                c.putArray("branches").add(Json.object().put("when", "state." + approve + ".decision = 'REJECT'").put("next", rejected));
                c.put("otherwise", id);
                extra.add(c);
                extra.add(Json.object().put("id", rejected).put("type", "fail")
                        .put("reason", n.get("tool").asText() + " was rejected by a person"));
                redirect.put(id, entry);
                guardrails.add(id + ": approval by " + rule.approval().role()
                        + (rule.approval().when() == null ? "" : " when " + rule.approval().when()));
            }
        }
        // Every edge into a guarded tool now goes to its approval. Edges inside the guardrail keep their target.
        for (JsonNode jn : nodes) redirectEdges((ObjectNode) jn, redirect);
        if (redirect.containsKey(start)) start = redirect.get(start);
        for (JsonNode e : extra) nodes.add(e);

        ObjectNode spec = Json.object().put("schemaVersion", GraphSpec.SCHEMA_VERSION).put("id", specId).put("start", start);
        spec.set("nodes", nodes);
        ValidationResult v = validator.validate(spec);
        List<String> all = new ArrayList<>(v.errors());
        for (String w : v.warnings()) if (w.contains("cannot be reached")) all.add(w);
        if (!all.isEmpty()) return new Result(null, all, guardrails);
        return new Result(spec, List.of(), guardrails);
    }

    private static void check(List<String> errors, String id, JsonNode n, String field, List<String> allowed) {
        if (!n.has(field)) return;
        String v = n.get(field).asText();
        if (allowed == null || !allowed.contains(v)) {
            errors.add(id + ": " + field + " " + v + " is not allowed" + (allowed == null ? "" : "; allowed: " + allowed));
        }
    }

    private static void redirectEdges(ObjectNode n, Map<String, String> redirect) {
        for (String f : List.of("next", "otherwise", "onError", "join")) {
            if (n.has(f) && redirect.containsKey(n.get(f).asText())) n.put(f, redirect.get(n.get(f).asText()));
        }
        if (n.has("branches")) {
            for (JsonNode b : n.get("branches")) {
                if (b.has("next") && redirect.containsKey(b.get("next").asText())) {
                    ((ObjectNode) b).put("next", redirect.get(b.get("next").asText()));
                }
            }
        }
        if (n.has("paths")) {
            ArrayNode p = (ArrayNode) n.get("paths");
            for (int i = 0; i < p.size(); i++) if (redirect.containsKey(p.get(i).asText())) p.set(i, Json.text(redirect.get(p.get(i).asText())));
        }
    }
}
