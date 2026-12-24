package com.provenmap.durableagents.viewer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.DurableAgents;
import com.provenmap.durableagents.agent.AgentCall;
import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.agent.ToolGrant;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.participant.ParticipantId;
import com.provenmap.durableagents.participant.Registration;
import com.provenmap.durableagents.trigger.Trigger;
import com.provenmap.durableagents.workflow.GraphSpec;
import com.provenmap.durableagents.workflow.NodeSpec;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Who may work with whom, from what is registered: triggers, workflow specs, agent definitions, tools, people and
 * robots. The work map draws this before any work has moved. Its ids are the ones the activity notices use
 * ({@code agent:returns-classifier}, {@code tool:issue_refund}), so live work lights up the same nodes and edges.
 */
final class Topology {

    private final DurableAgents runtime;
    private final Map<String, ObjectNode> nodes = new LinkedHashMap<>();
    private final Map<String, Set<String>> edges = new LinkedHashMap<>();
    private final ObjectNode steps = Json.object();

    private Topology(DurableAgents runtime) {
        this.runtime = runtime;
    }

    /** The map for the given workflow ids; ids that are not published are left out. */
    static CompletionStage<JsonNode> of(DurableAgents runtime, Collection<String> workflowIds) {
        List<CompletableFuture<GraphSpec>> specs = new ArrayList<>();
        for (String id : new TreeSet<>(workflowIds)) {
            specs.add(runtime.workflows().spec(id, null).toCompletableFuture().exceptionally(e -> null));
        }
        CompletableFuture<List<Registration>> found = runtime.directory().find(null, null).toCompletableFuture()
                .exceptionally(e -> List.of());
        return CompletableFuture.allOf(specs.toArray(CompletableFuture[]::new)).thenCombine(found, (v, who) ->
                new Topology(runtime).build(specs.stream().map(CompletableFuture::join)
                        .filter(java.util.Objects::nonNull).toList(), who));
    }

    private JsonNode build(List<GraphSpec> specs, List<Registration> who) {
        Set<String> scheduled = new LinkedHashSet<>();
        for (Trigger t : runtime.services().triggers.all()) {
            String on = t.kind() == Trigger.Kind.EVENT ? "Fires on the event " + t.eventType()
                    : t.cron() != null ? "Fires on the schedule " + t.cron() : "Fires every " + readable(t.every());
            String id = node("trigger", t.name(), on);
            if (t.kind() == Trigger.Kind.SCHEDULE) nodes.get(id).put("icon", "clock");
            boolean workflow = t.target() == Trigger.Target.WORKFLOW;
            edge(id, (workflow ? "workflow:" : "agent:") + t.targetName(), "starts it");
            if (workflow && t.kind() == Trigger.Kind.SCHEDULE) scheduled.add(t.targetName());
        }
        for (Registration r : who) {
            if (r.id().kind() == ParticipantId.Kind.AGENT) continue; // Drawn from its definition below.
            List<String> caps = r.capabilities().stream().map(c -> c.limits() == null || c.limits().isEmpty()
                    ? c.name() : c.name() + " " + c.limits()).toList();
            boolean person = r.id().kind() == ParticipantId.Kind.PERSON;
            ObjectNode n = nodes.get(node(person ? "person" : "robot", r.id().id(), "Can do: " + String.join(", ", caps)));
            if (person) runtime.services().people.find(r.id().id()).ifPresent(p -> n.put("name", p.displayName()));
        }
        for (GraphSpec s : specs) {
            node("workflow", s.id(), s.description());
            if (!scheduled.contains(s.id())) {
                edge(node("app", "application", "The application itself: a shop front, a chat window, another service"),
                        "workflow:" + s.id(), "starts it");
            }
            ObjectNode names = steps.putObject(s.id());
            for (NodeSpec n : s.nodes()) {
                names.putObject(n.id()).put("name", n.name() == null ? n.id() : n.name()).put("type", n.type());
                step("workflow:" + s.id(), n, who);
            }
        }
        for (String type : new TreeSet<>(runtime.registry().types())) {
            AgentDefinition def = runtime.registry().latest(type).orElse(null);
            if (def != null) agent(def, who);
        }
        // An agent nothing else hands work to is one the application asks directly.
        for (String type : new TreeSet<>(runtime.registry().types())) {
            if (edges.keySet().stream().noneMatch(k -> k.endsWith("\u0000agent:" + type))) {
                edge(node("app", "application", "The application itself: a shop front, a chat window, another service"),
                        "agent:" + type, "asks it directly");
            }
        }
        ObjectNode out = Json.object();
        var ns = out.putArray("nodes");
        nodes.values().forEach(ns::add);
        var es = out.putArray("edges");
        edges.forEach((key, why) -> {
            String[] ends = key.split("\u0000");
            if (!nodes.containsKey(ends[0]) || !nodes.containsKey(ends[1])) return;
            var e = es.addObject().put("from", ends[0]).put("to", ends[1]);
            why.forEach(e.putArray("why")::add);
        });
        out.set("steps", steps);
        return out;
    }

    private void step(String from, NodeSpec n, List<Registration> who) {
        String label = n.name() == null ? n.id() : n.name();
        switch (n.type()) {
            case "agent" -> edge(from, "agent:" + n.agent(), label);
            case "tool" -> edge(from, tool(n.tool()), label);
            case "human" -> edge(from, node("role", n.role(), "An inbox anyone with this role can answer"), label);
            case "external" -> edge(from, node("system", n.system(), "An outside system that answers later"), label);
            case "subflow" -> edge(from, "workflow:" + n.workflow(), label);
            case "task" -> {
                if (n.assignTo() == null) return;
                List<String> kinds = n.assignTo().kinds() == null || n.assignTo().kinds().isEmpty()
                        ? List.of("person") : n.assignTo().kinds();
                for (Registration r : who) {
                    if (kinds.contains(r.id().kind().word()) && r.can(n.assignTo().capability())) {
                        edge(from, r.id().toString(), label);
                    }
                }
            }
            case "plan" -> {
                edge(from, "agent:" + n.agent(), label);
                if (n.allow() == null || n.allow().tools() == null) return;
                for (NodeSpec.PlanTool t : n.allow().tools()) edge(from, tool(t.tool()), "a step the plan may use: " + label);
            }
            default -> { }
        }
    }

    private void agent(AgentDefinition def, List<Registration> who) {
        String id = node("agent", def.type(), def.purpose());
        ObjectNode n = nodes.get(id);
        if (def.model() != null) n.put("model", def.model().primary());
        for (ToolGrant g : def.tools()) {
            edge(id, tool(g.tool()), "may call it");
            if (g.approval() != null && g.approval().role() != null) {
                edge(id, node("role", g.approval().role(), "An inbox anyone with this role can answer"),
                        "asks before " + g.tool() + (g.approval().condition() == null ? "" : " when " + g.approval().condition()));
            }
        }
        for (AgentCall c : def.agentCalls()) {
            if (c.agentType() != null) {
                edge(id, "agent:" + c.agentType(), "may ask it");
                continue;
            }
            for (Registration r : who) {
                if (r.id().kind() == ParticipantId.Kind.AGENT && !r.id().id().equals(def.type()) && r.can(c.capability())) {
                    edge(id, r.id().toString(), "may ask it (" + c.capability() + ")");
                }
            }
        }
    }

    private String tool(String name) {
        return node("tool", name, runtime.tools().get(name).map(t -> t.descriptor().description()).orElse(null));
    }

    private String node(String kind, String label, String about) {
        String id = kind + ":" + label;
        nodes.computeIfAbsent(id, k -> Json.object().put("id", id).put("kind", kind).put("label", label)
                .put("about", about == null || about.isBlank() ? null : about));
        return id;
    }

    private void edge(String from, String to, String why) {
        edges.computeIfAbsent(from + "\u0000" + to, k -> new LinkedHashSet<>()).add(why);
    }

    private static String readable(java.time.Duration d) {
        return d.toSeconds() % 60 == 0 ? d.toMinutes() + " min" : d.toSeconds() + " s";
    }
}
