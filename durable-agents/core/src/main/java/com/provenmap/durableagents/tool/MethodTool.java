package com.provenmap.durableagents.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.json.Description;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.json.JsonSchemas;
import com.provenmap.durableagents.json.OptionalField;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** A tool backed by a Java method annotated with {@link AgentTool}. */
final class MethodTool implements Tool {

    private final Object target;
    /** The method as written: its parameter names, generic types and annotations describe the tool. */
    private final Method declared;
    /** The method that is called. On a proxy, it is the proxy's own override of {@link #declared}. */
    private final Method method;
    private final ToolDescriptor descriptor;
    private final boolean singleRecordArg;

    MethodTool(Object target, Method method, AgentTool ann) {
        this(target, method, method, ann);
    }

    MethodTool(Object target, Method declared, Method invoked, AgentTool ann) {
        this.target = target;
        this.declared = declared;
        this.method = invoked;
        invoked.setAccessible(true);
        String name = ann.name().isEmpty() ? snake(declared.getName()) : ann.name();
        Parameter[] visible = java.util.Arrays.stream(declared.getParameters())
                .filter(p -> p.getType() != ToolInvocation.class).toArray(Parameter[]::new);
        this.singleRecordArg = visible.length == 1 && visible[0].getType().isRecord();
        JsonNode schema;
        if (singleRecordArg) {
            schema = JsonSchemas.forType(visible[0].getParameterizedType());
        } else {
            ObjectNode s = Json.object().put("type", "object");
            ObjectNode props = s.putObject("properties");
            ArrayNode required = s.putArray("required");
            for (Parameter p : visible) {
                ObjectNode ps = JsonSchemas.forType(p.getParameterizedType());
                Description d = p.getAnnotation(Description.class);
                if (d != null) ps.put("description", d.value());
                props.set(p.getName(), ps);
                if (!p.isAnnotationPresent(OptionalField.class)) required.add(p.getName());
            }
            s.put("additionalProperties", false);
            schema = s;
        }
        this.descriptor = new ToolDescriptor(name, ann.description(), schema, null, ann.readOnly(), ann.idempotent(),
                ann.scope().isEmpty() ? null : ann.scope());
    }

    static String snake(String camel) {
        return camel.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase();
    }

    @Override
    public ToolDescriptor descriptor() {
        return descriptor;
    }

    @Override
    public CompletionStage<JsonNode> invoke(ToolInvocation invocation) {
        Object[] args;
        try {
            args = bind(invocation);
        } catch (IllegalArgumentException e) {
            return CompletableFuture.failedFuture(ToolException.rejected("Invalid arguments: " + e.getMessage()));
        }
        try {
            Object result = method.invoke(target, args);
            if (result instanceof CompletionStage<?> stage) {
                return stage.thenApply(Json::toJson);
            }
            return CompletableFuture.completedFuture(Json.toJson(result));
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ToolException te) return CompletableFuture.failedFuture(te);
            return CompletableFuture.failedFuture(new ToolException(ToolException.Kind.FATAL,
                    cause.getClass().getSimpleName() + ": " + cause.getMessage(), cause));
        } catch (IllegalAccessException e) {
            return CompletableFuture.failedFuture(new ToolException(ToolException.Kind.FATAL, e.getMessage(), e));
        }
    }

    private Object[] bind(ToolInvocation invocation) {
        Parameter[] params = declared.getParameters();
        Object[] values = new Object[params.length];
        JsonNode args = invocation.arguments() == null ? Json.object() : invocation.arguments();
        for (int i = 0; i < params.length; i++) {
            Parameter p = params[i];
            if (p.getType() == ToolInvocation.class) {
                values[i] = invocation;
            } else if (singleRecordArg) {
                values[i] = Json.mapper().convertValue(args, Json.mapper().constructType(p.getParameterizedType()));
            } else {
                JsonNode v = args.get(p.getName());
                values[i] = v == null || v.isNull()
                        ? (p.getType().isPrimitive() ? defaultPrimitive(p.getType()) : null)
                        : Json.mapper().convertValue(v, Json.mapper().constructType(p.getParameterizedType()));
            }
        }
        return values;
    }

    private static Object defaultPrimitive(Class<?> t) {
        if (t == boolean.class) return false;
        if (t == long.class) return 0L;
        if (t == double.class) return 0d;
        if (t == float.class) return 0f;
        return 0;
    }
}
