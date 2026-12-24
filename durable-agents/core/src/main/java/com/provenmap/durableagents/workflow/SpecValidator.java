package com.provenmap.durableagents.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.agent.AgentRegistry;
import com.provenmap.durableagents.expr.ExpressionEngine;
import com.provenmap.durableagents.expr.ExpressionException;
import com.provenmap.durableagents.json.SchemaValidator;
import com.provenmap.durableagents.tool.ToolRegistry;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks a graph spec before it can be published: structure, node fields, references to agents, tools,
 * external systems and other workflows, durations, and every expression, including the state fields it reads.
 */
public final class SpecValidator {

    static final Set<String> TYPES = Set.of("agent", "tool", "decision", "human", "task", "external", "timer", "event",
            "subflow", "parallel", "join", "end", "fail", "plan");
    private static final Set<String> CALLING = Set.of("agent", "tool", "human", "task", "external", "event", "subflow",
            "timer", "plan");
    private static final Pattern STATE_READ = Pattern.compile("\\bstate\\.([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern PATH = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*");

    private final ExpressionEngine expressions;
    private final AgentRegistry agents;
    private final ToolRegistry tools;
    private final Set<String> externalSystems;
    private final Predicate<String> workflowExists;

    /** Any of the registries may be null, in which case references to them are not checked. */
    public SpecValidator(ExpressionEngine expressions, AgentRegistry agents, ToolRegistry tools,
                         Set<String> externalSystems, Predicate<String> workflowExists) {
        this.expressions = expressions;
        this.agents = agents;
        this.tools = tools;
        this.externalSystems = externalSystems;
        this.workflowExists = workflowExists;
    }

    /** Validates spec JSON, including the parse. */
    public ValidationResult validate(JsonNode json) {
        List<String> errors = new ArrayList<>();
        for (String e : SchemaValidator.validate(GraphSpecs.schema(), json)) errors.add("schema: " + e);
        if (!errors.isEmpty()) return new ValidationResult(errors, List.of());
        GraphSpec spec;
        try {
            spec = GraphSpecs.parse(json);
        } catch (IllegalArgumentException e) {
            return new ValidationResult(List.of(e.getMessage()), List.of());
        }
        return validate(spec);
    }

    public ValidationResult validate(GraphSpec spec) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (!GraphSpec.SCHEMA_VERSION.equals(spec.schemaVersion())) {
            errors.add("schemaVersion must be \"" + GraphSpec.SCHEMA_VERSION + "\"");
        }
        if (spec.id() == null || !spec.id().matches("[A-Za-z0-9][A-Za-z0-9_.-]*")) {
            errors.add("id must be letters, digits, '.', '_' or '-'");
        }
        if (spec.nodes().isEmpty()) errors.add("the spec has no nodes");
        Map<String, NodeSpec> byId = new HashMap<>();
        for (NodeSpec n : spec.nodes()) {
            if (n.id() == null || n.id().isBlank()) {
                errors.add("a node has no id");
                continue;
            }
            if (!n.id().matches("[A-Za-z0-9_-]+")) errors.add(n.id() + ": id must be letters, digits, '_' or '-'");
            if (byId.put(n.id(), n) != null) errors.add(n.id() + ": duplicate node id");
        }
        if (spec.start() == null || !byId.containsKey(spec.start())) errors.add("start node " + spec.start() + " does not exist");
        if (spec.inputSchema() != null) {
            String e = SchemaValidator.checkSchema(spec.inputSchema());
            if (e != null) errors.add("inputSchema does not compile: " + e);
        }

        Set<String> stateFields = new HashSet<>();
        if (spec.stateSchema() != null && spec.stateSchema().has("properties")) {
            spec.stateSchema().get("properties").fieldNames().forEachRemaining(stateFields::add);
        }
        if (spec.inputSchema() != null && spec.inputSchema().has("properties")) {
            spec.inputSchema().get("properties").fieldNames().forEachRemaining(stateFields::add);
        }
        boolean checkStateReads = spec.stateSchema() != null || spec.inputSchema() != null;
        for (NodeSpec n : spec.nodes()) {
            if (n.id() == null) continue;
            if (TYPES.contains(n.type()) && !Set.of("decision", "end", "fail", "join", "parallel", "timer").contains(n.type())) {
                String path = n.outputPath();
                if (!PATH.matcher(path).matches()) errors.add(n.id() + ": output \"" + path + "\" is not a dot path");
                stateFields.add(path.split("\\.")[0]);
            }
        }

        Set<String> compensationNodes = new HashSet<>();
        for (NodeSpec n : spec.nodes()) if (n.compensate() != null) compensationNodes.add(n.compensate());

        for (NodeSpec n : spec.nodes()) {
            if (n.id() == null) continue;
            String id = n.id();
            if (!TYPES.contains(n.type())) {
                errors.add(id + ": unknown type \"" + n.type() + "\"; expected one of " + new java.util.TreeSet<>(TYPES));
                continue;
            }
            Set<String> targets = new LinkedHashSet<>();
            switch (n.type()) {
                case "end", "fail" -> {
                    if (n.next() != null) errors.add(id + ": an " + n.type() + " node has no next");
                }
                case "decision" -> {
                    if (n.branches() == null || n.branches().isEmpty()) errors.add(id + ": a decision needs branches");
                    else for (NodeSpec.Branch b : n.branches()) {
                        if (b.when() == null) errors.add(id + ": a branch has no condition");
                        if (b.next() == null) errors.add(id + ": a branch has no next");
                        else targets.add(b.next());
                    }
                    if (n.otherwise() == null) errors.add(id + ": a decision needs otherwise");
                    else targets.add(n.otherwise());
                }
                case "parallel" -> {
                    if (n.paths() == null || n.paths().size() < 2) errors.add(id + ": parallel needs at least two paths");
                    else targets.addAll(n.paths());
                    if (n.join() == null || !byId.containsKey(n.join()) || !"join".equals(byId.get(n.join()).type())) {
                        errors.add(id + ": parallel needs join, the id of a join node");
                    }
                }
                default -> {
                    // A node that only undoes another step runs from the compensation queue and needs no next.
                    if (n.next() == null && !compensationNodes.contains(id)) errors.add(id + ": has no next node");
                }
            }
            if (n.next() != null) targets.add(n.next());
            if (n.onError() != null) targets.add(n.onError());
            if (n.compensate() != null) {
                targets.add(n.compensate());
                if (!CALLING.contains(n.type())) errors.add(id + ": only steps that call out can have compensate");
            }
            for (String target : targets) {
                if (!byId.containsKey(target)) errors.add(id + ": refers to node " + target + ", which does not exist");
            }
            if (n.retry() != null) {
                if (n.retry().maxAttempts() < 1) errors.add(id + ": retry.maxAttempts must be at least 1");
                checkDuration(errors, id, "retry.backoff", n.retry().backoff());
                checkDuration(errors, id, "retry.maxBackoff", n.retry().maxBackoff());
            }
            checkDuration(errors, id, "timeout", n.timeout());

            switch (n.type()) {
                case "agent" -> {
                    if (n.agent() == null) errors.add(id + ": an agent node needs agent");
                    else if (agents != null && agents.latest(n.agent()).isEmpty()) errors.add(id + ": no agent named " + n.agent());
                    if (n.session() != null && !Set.of("instance", "step").contains(n.session())) {
                        errors.add(id + ": session must be \"instance\" or \"step\"");
                    }
                }
                case "tool" -> {
                    if (n.tool() == null) errors.add(id + ": a tool node needs tool");
                    else if (tools != null && !tools.contains(n.tool())) errors.add(id + ": no tool named " + n.tool());
                }
                case "human" -> {
                    if (n.role() == null) errors.add(id + ": a human node needs role");
                }
                case "task" -> {
                    // Capabilities are registered at run time, so only their presence is checked here.
                    if (n.assignTo() == null || n.assignTo().capability() == null || n.assignTo().capability().isBlank()) {
                        errors.add(id + ": a task node needs assignTo.capability");
                    } else if (n.assignTo().kinds() != null && n.assignTo().kinds().isEmpty()) {
                        errors.add(id + ": assignTo.kinds must name at least one kind, or be left out");
                    }
                }
                case "plan" -> {
                    if (n.agent() == null) errors.add(id + ": a plan node needs agent (the planner)");
                    else if (agents != null && agents.latest(n.agent()).isEmpty()) errors.add(id + ": no agent named " + n.agent());
                    if (n.goal() == null || n.goal().isBlank()) errors.add(id + ": a plan node needs goal");
                    if (n.allow() == null) errors.add(id + ": a plan node needs allow");
                    else {
                        if (n.allow().nodeTypes() != null) {
                            for (String t : n.allow().nodeTypes()) {
                                if (!TYPES.contains(t)) errors.add(id + ": allow.nodeTypes has unknown type " + t);
                                if ("plan".equals(t)) errors.add(id + ": a plan cannot contain a plan node");
                            }
                        }
                        if (n.allow().tools() != null && tools != null) {
                            for (NodeSpec.PlanTool pt : n.allow().tools()) {
                                if (!tools.contains(pt.tool())) errors.add(id + ": allow.tools names " + pt.tool() + ", which is not registered");
                                if (pt.compensate() != null && !tools.contains(pt.compensate())) {
                                    errors.add(id + ": compensate tool " + pt.compensate() + " is not registered");
                                }
                            }
                        }
                        if (n.allow().tools() != null) {
                            for (NodeSpec.PlanTool pt : n.allow().tools()) {
                                if (pt.approval() != null && pt.approval().when() != null) {
                                    try {
                                        expressions.check(pt.approval().when());
                                    } catch (ExpressionException ex) {
                                        errors.add(id + ": allow.tools " + pt.tool() + " approval: " + ex.getMessage());
                                    }
                                }
                            }
                        }
                        if (n.allow().agents() != null && agents != null) {
                            for (String a : n.allow().agents()) if (agents.latest(a).isEmpty()) errors.add(id + ": no agent named " + a);
                        }
                    }
                    if (n.limits() != null) checkDuration(errors, id, "limits.timeout", n.limits().timeout());
                }
                case "external" -> {
                    if (n.system() == null) errors.add(id + ": an external node needs system");
                    else if (externalSystems != null && !externalSystems.contains(n.system())) {
                        errors.add(id + ": no external task handler for system " + n.system());
                    }
                }
                case "timer" -> {
                    if ((n.duration() == null) == (n.until() == null)) errors.add(id + ": a timer needs either duration or until");
                    checkDuration(errors, id, "duration", n.duration());
                }
                case "event" -> {
                    if (n.event() == null) errors.add(id + ": an event node needs event");
                    if (n.correlation() == null) errors.add(id + ": an event node needs correlation");
                }
                case "subflow" -> {
                    if (n.workflow() == null) errors.add(id + ": a subflow node needs workflow");
                    else if (n.workflow().equals(spec.id())) errors.add(id + ": a workflow cannot start itself");
                    else if (workflowExists != null && !workflowExists.test(n.workflow())) {
                        warnings.add(id + ": workflow " + n.workflow() + " is not published yet");
                    }
                }
                default -> { }
            }

            List<String> exprs = new ArrayList<>();
            if (n.input() != null) exprs.add(n.input());
            if (n.until() != null) exprs.add(n.until());
            if (n.correlation() != null) exprs.add(n.correlation());
            if (n.result() != null) exprs.add(n.result());
            if (n.assignTo() != null && n.assignTo().when() != null) exprs.add(n.assignTo().when());
            if (n.approvePlan() != null && n.approvePlan().when() != null) exprs.add(n.approvePlan().when());
            if (n.branches() != null) for (NodeSpec.Branch b : n.branches()) if (b.when() != null) exprs.add(b.when());
            for (String e : exprs) {
                try {
                    expressions.check(e);
                } catch (ExpressionException ex) {
                    errors.add(id + ": " + ex.getMessage());
                    continue;
                }
                if (checkStateReads) {
                    Matcher m = STATE_READ.matcher(e);
                    while (m.find()) {
                        if (!stateFields.contains(m.group(1))) {
                            errors.add(id + ": expression reads state." + m.group(1)
                                    + ", which no schema or node output declares");
                        }
                    }
                }
            }
        }

        if (spec.start() != null && byId.containsKey(spec.start())) {
            Set<String> reached = new HashSet<>();
            Deque<String> queue = new ArrayDeque<>(List.of(spec.start()));
            Set<String> compensations = new HashSet<>();
            while (!queue.isEmpty()) {
                String cur = queue.pop();
                if (!reached.add(cur)) continue;
                NodeSpec n = byId.get(cur);
                if (n == null) continue;
                if (n.next() != null) queue.add(n.next());
                if (n.onError() != null) queue.add(n.onError());
                if (n.otherwise() != null) queue.add(n.otherwise());
                if (n.branches() != null) n.branches().forEach(b -> { if (b.next() != null) queue.add(b.next()); });
                if (n.paths() != null) queue.addAll(n.paths());
                if (n.join() != null) queue.add(n.join());
                if (n.compensate() != null) compensations.add(n.compensate());
            }
            for (NodeSpec n : spec.nodes()) {
                if (n.id() != null && !reached.contains(n.id()) && !compensations.contains(n.id())) {
                    warnings.add(n.id() + ": cannot be reached from the start node");
                }
            }
            boolean hasEnd = spec.nodes().stream().anyMatch(n -> "end".equals(n.type()) && reached.contains(n.id()));
            if (!hasEnd) errors.add("no end node can be reached from the start node");
        }
        return new ValidationResult(List.copyOf(errors), List.copyOf(warnings));
    }

    private static void checkDuration(List<String> errors, String id, String field, String value) {
        if (value == null) return;
        try {
            Duration d = Duration.parse(value);
            if (d.isNegative()) errors.add(id + ": " + field + " must not be negative");
        } catch (DateTimeParseException e) {
            errors.add(id + ": " + field + " \"" + value + "\" is not an ISO-8601 duration such as PT30S");
        }
    }
}
