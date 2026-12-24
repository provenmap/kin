package com.provenmap.durableagents.skill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.agent.AgentCall;
import com.provenmap.durableagents.agent.ToolGrant;
import com.provenmap.durableagents.approval.ApprovalRule;
import com.provenmap.durableagents.hook.AgentHook;
import com.provenmap.durableagents.json.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A named, versioned package that gives an agent one ability: instructions, the tools it needs with their approval
 * rules, reference material, settings with defaults, and hooks. Agents add skills directly or through profiles.
 *
 * <pre>{@code
 * Skill.builder("refund-handling", "3")
 *     .description("Refund rules and the refund tools")
 *     .instructions("Refund only delivered orders. Refunds above {{settings.maxAmount}} need finance.")
 *     .tool("lookup_order")
 *     .tool("issue_refund", ApprovalRule.above("args.amount > settings.maxAmount", "finance"))
 *     .setting("maxAmount", "number", 80)
 *     .build();
 * }</pre>
 *
 * @param settingsSchema a JSON Schema of the settings; each property's {@code default} is the default value
 * @param loading        always in the prompt, or loaded by the model when it needs the skill
 * @param requires       other skills this one needs, by id
 */
public record Skill(String id, String version, String description, List<InstructionSection> instructions,
                    List<ToolGrant> tools, List<AgentCall> agentCalls, Map<String, String> resources,
                    JsonNode settingsSchema, List<AgentHook> hooks, List<String> requires, Loading loading) {

    public enum Loading {
        /** The instructions are always in the system prompt and the tools always offered. */
        ALWAYS,
        /** The model sees the skill's id and description and loads it with the {@code use_skill} tool. */
        ON_DEMAND
    }

    public Skill {
        instructions = List.copyOf(instructions);
        tools = List.copyOf(tools);
        agentCalls = agentCalls == null ? List.of() : List.copyOf(agentCalls);
        resources = resources == null ? Map.of() : Map.copyOf(resources);
        hooks = hooks == null ? List.of() : List.copyOf(hooks);
        requires = requires == null ? List.of() : List.copyOf(requires);
        loading = loading == null ? Loading.ALWAYS : loading;
    }

    /** The default settings, from the schema's {@code default} values. */
    public ObjectNode defaults() {
        ObjectNode out = Json.object();
        if (settingsSchema == null) return out;
        settingsSchema.path("properties").fields().forEachRemaining(e -> {
            if (e.getValue().has("default")) out.set(e.getKey(), e.getValue().get("default"));
        });
        return out;
    }

    public static Builder builder(String id, String version) {
        return new Builder(id, version);
    }

    public static final class Builder {
        private final String id;
        private final String version;
        private String description = "";
        private final List<InstructionSection> instructions = new ArrayList<>();
        private final List<ToolGrant> tools = new ArrayList<>();
        private final List<AgentCall> agentCalls = new ArrayList<>();
        private final Map<String, String> resources = new LinkedHashMap<>();
        private final ObjectNode settings = Json.object().put("type", "object");
        private final List<AgentHook> hooks = new ArrayList<>();
        private final List<String> requires = new ArrayList<>();
        private Loading loading = Loading.ALWAYS;

        private Builder(String id, String version) {
            if (id == null || id.isBlank()) throw new IllegalArgumentException("A skill needs an id");
            this.id = id;
            this.version = version == null ? "1" : version;
        }

        public Builder description(String d) { this.description = d; return this; }

        /** Adds a section of instructions; its id is the skill id, then a number. */
        public Builder instructions(String text) {
            return section(id + (instructions.isEmpty() ? "" : "-" + (instructions.size() + 1)), null, text);
        }

        public Builder section(String sectionId, String title, String text) {
            instructions.add(new InstructionSection(sectionId, title, text, id, null));
            return this;
        }

        public Builder tool(String name) { return tool(name, ApprovalRule.never()); }

        public Builder tool(String name, ApprovalRule rule) { tools.add(new ToolGrant(name, null, rule)); return this; }

        public Builder agent(AgentCall call) { agentCalls.add(call); return this; }

        /** Reference text the model can read with {@code read_skill_resource}, or that instructions can name. */
        public Builder resource(String name, String text) { resources.put(name, text); return this; }

        /** A setting with a JSON type ({@code number}, {@code string}, {@code boolean}) and a default. */
        public Builder setting(String name, String type, Object defaultValue) {
            ObjectNode props = settings.has("properties") ? (ObjectNode) settings.get("properties")
                    : settings.putObject("properties");
            ObjectNode p = props.putObject(name).put("type", type);
            if (defaultValue != null) p.set("default", Json.toJson(defaultValue));
            return this;
        }

        public Builder settingsSchema(JsonNode schema) {
            settings.removeAll();
            settings.setAll((ObjectNode) schema);
            return this;
        }

        public Builder hook(AgentHook h) { hooks.add(h); return this; }

        public Builder requires(String skillId) { requires.add(skillId); return this; }

        public Builder onDemand() { this.loading = Loading.ON_DEMAND; return this; }

        public Skill build() {
            return new Skill(id, version, description, instructions, tools, agentCalls, resources,
                    settings.has("properties") ? settings : null, hooks, requires, loading);
        }
    }
}
