package com.provenmap.durableagents.tool;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** The tools known on this node. Every node must register the same tools. */
public final class ToolRegistry {

    private final Map<String, Tool> tools = new ConcurrentHashMap<>();

    public ToolRegistry register(Tool tool) {
        String name = tool.descriptor().name();
        if (tools.putIfAbsent(name, tool) != null) {
            throw new IllegalArgumentException("A tool named " + name + " is already registered");
        }
        return this;
    }

    /** Registers every method of {@code target} annotated with {@link AgentTool}. */
    public ToolRegistry registerAnnotated(Object target) {
        int found = 0;
        for (Method m : target.getClass().getMethods()) {
            AgentTool ann = m.getAnnotation(AgentTool.class);
            if (ann != null) {
                register(new MethodTool(target, m, ann));
                found++;
            }
        }
        if (found == 0) {
            throw new IllegalArgumentException(target.getClass().getName() + " has no public @AgentTool methods");
        }
        return this;
    }

    public ToolRegistry registerAll(Collection<? extends Tool> list) {
        list.forEach(this::register);
        return this;
    }

    public Optional<Tool> get(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    public List<ToolDescriptor> descriptors() {
        return tools.values().stream().map(Tool::descriptor)
                .sorted(java.util.Comparator.comparing(ToolDescriptor::name)).toList();
    }

    public boolean contains(String name) {
        return tools.containsKey(name);
    }
}
