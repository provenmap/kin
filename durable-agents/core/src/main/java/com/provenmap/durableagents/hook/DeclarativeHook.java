package com.provenmap.durableagents.hook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.internal.JsonSerializable;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ModelRequest;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * A hook written as data: a JSONata condition and an action. It can be published while the cluster runs, from code or
 * from the console, so a rule like "ask finance before any refund over 500" needs no deploy.
 *
 * <pre>{@code
 * {"id": "big-refunds", "point": "BEFORE_TOOL_CALL", "tools": ["issue_refund"],
 *  "when": "args.amount > 500", "action": "ASK", "role": "finance", "message": "Refunds over 500 need finance"}
 * }</pre>
 *
 * <p>The condition reads {@code tool}, {@code args}, {@code result}, {@code input}, {@code output}, {@code settings}
 * and {@code agentType}. With no condition the action always applies.
 *
 * @param tools  for tool points: only these tools; empty means all
 * @param path   for SET (arguments) and REDACT (result): a dot path such as {@code customer.email}
 * @param value  for SET: the value to put at {@code path}
 */
public record DeclarativeHook(String id, String version, HookPoint point, List<String> tools, String when,
                              Action action, String path, JsonNode value, String message, String role)
        implements AgentHook, JsonSerializable {

    public enum Action { DENY, ASK, SET, REDACT, ADD_CONTEXT, REFUSE, REJECT, BLOCK }

    public DeclarativeHook {
        tools = tools == null ? List.of() : List.copyOf(tools);
        version = version == null ? "1" : version;
        if (id == null || point == null || action == null) throw new IllegalArgumentException("A hook needs id, point and action");
    }

    public static DeclarativeHook parse(JsonNode json) {
        return Json.fromJson(json, DeclarativeHook.class);
    }

    @Override
    public Set<HookPoint> points() {
        return Set.of(point);
    }

    private boolean applies(HookContext ctx, ObjectNode doc, String tool) {
        if (tool != null && !tools.isEmpty() && !tools.contains(tool)) return false;
        if (when == null || when.isBlank()) return true;
        doc.set("settings", ctx.settings() == null ? Json.object() : ctx.settings());
        doc.put("agentType", ctx.agentType());
        return ctx.expressions().evaluateBoolean(when, doc);
    }

    private CompletionStage<HookDecision> decide(HookDecision d) {
        return CompletableFuture.completedFuture(d);
    }

    @Override
    public CompletionStage<HookDecision> turnStart(HookContext ctx, JsonNode input) {
        ObjectNode doc = Json.object();
        doc.set("input", input);
        if (!applies(ctx, doc, null)) return AgentHook.done();
        return decide(action == Action.REFUSE ? HookDecision.refuse(message) : HookDecision.proceed());
    }

    @Override
    public CompletionStage<HookDecision> beforeModelCall(HookContext ctx, ModelRequest request) {
        if (!applies(ctx, Json.object(), null)) return AgentHook.done();
        return decide(switch (action) {
            case ADD_CONTEXT -> HookDecision.addContext(message);
            case REFUSE -> HookDecision.refuse(message);
            default -> HookDecision.proceed();
        });
    }

    @Override
    public CompletionStage<HookDecision> beforeToolCall(HookContext ctx, String tool, JsonNode args) {
        ObjectNode doc = Json.object().put("tool", tool);
        doc.set("args", args);
        if (!applies(ctx, doc, tool)) return AgentHook.done();
        return decide(switch (action) {
            case DENY -> HookDecision.deny(message == null ? "Not allowed by rule " + id : message);
            case ASK -> HookDecision.ask(role == null ? "operator" : role, message);
            case SET -> HookDecision.replace(Json.withValueAt(args == null ? Json.object() : args, path, value),
                    message == null ? "Set " + path : message);
            default -> HookDecision.proceed();
        });
    }

    @Override
    public CompletionStage<HookDecision> afterToolCall(HookContext ctx, String tool, JsonNode args, JsonNode result) {
        ObjectNode doc = Json.object().put("tool", tool);
        doc.set("args", args);
        doc.set("result", result);
        if (!applies(ctx, doc, tool)) return AgentHook.done();
        if (action != Action.REDACT || path == null || result == null || !result.isObject()) return AgentHook.done();
        return decide(HookDecision.replace(Json.withoutValueAt(result, path), message == null ? "Removed " + path : message));
    }

    @Override
    public CompletionStage<HookDecision> beforeOutput(HookContext ctx, JsonNode output) {
        ObjectNode doc = Json.object();
        doc.set("output", output);
        if (!applies(ctx, doc, null)) return AgentHook.done();
        return decide(switch (action) {
            case REJECT -> HookDecision.reject(message);
            case BLOCK -> HookDecision.block(message);
            default -> HookDecision.proceed();
        });
    }
}
