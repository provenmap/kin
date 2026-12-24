package com.provenmap.durableagents.agent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The agent definitions and prompt versions known on this node. Every node must register the same ones.
 * The newest registered version of an agent is its published version, unless an operator has rolled back
 * (see {@link com.provenmap.durableagents.Agents#rollback}).
 */
public final class AgentRegistry {

    private final Map<String, LinkedHashMap<String, AgentDefinition>> agents = new ConcurrentHashMap<>();
    private final Map<String, LinkedHashMap<String, PromptTemplate>> prompts = new ConcurrentHashMap<>();

    public synchronized AgentRegistry register(AgentDefinition def) {
        agents.computeIfAbsent(def.type(), k -> new LinkedHashMap<>()).put(def.version(), def);
        registerPrompt(def.prompt());
        return this;
    }

    /** Registers another version of a prompt, for evals and replay against a new prompt. */
    public synchronized AgentRegistry registerPrompt(PromptTemplate p) {
        prompts.computeIfAbsent(p.id(), k -> new LinkedHashMap<>()).putIfAbsent(p.version(), p);
        return this;
    }

    public synchronized Optional<AgentDefinition> get(String type, String version) {
        Map<String, AgentDefinition> versions = agents.get(type);
        return versions == null ? Optional.empty() : Optional.ofNullable(versions.get(version));
    }

    public synchronized Optional<AgentDefinition> latest(String type) {
        LinkedHashMap<String, AgentDefinition> versions = agents.get(type);
        if (versions == null || versions.isEmpty()) return Optional.empty();
        AgentDefinition last = null;
        for (AgentDefinition d : versions.values()) last = d;
        return Optional.ofNullable(last);
    }

    public synchronized Optional<PromptTemplate> prompt(String id, String version) {
        Map<String, PromptTemplate> versions = prompts.get(id);
        return versions == null ? Optional.empty() : Optional.ofNullable(versions.get(version));
    }

    public synchronized List<String> versions(String type) {
        Map<String, AgentDefinition> versions = agents.get(type);
        return versions == null ? List.of() : List.copyOf(versions.keySet());
    }

    public Set<String> types() {
        return Set.copyOf(agents.keySet());
    }
}
