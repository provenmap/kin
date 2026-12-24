package com.provenmap.durableagents.hook;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.agent.TurnResult;
import com.provenmap.durableagents.model.ModelRequest;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

/** Hooks from lambdas, for the common cases. */
public final class Hooks {

    private Hooks() {}

    @FunctionalInterface
    public interface ToolCheck {
        HookDecision check(HookContext ctx, String tool, JsonNode args);
    }

    @FunctionalInterface
    public interface ResultChange {
        HookDecision change(HookContext ctx, String tool, JsonNode args, JsonNode result);
    }

    public static AgentHook beforeToolCall(String id, ToolCheck check) {
        return new AgentHook() {
            public String id() { return id; }
            public Set<HookPoint> points() { return Set.of(HookPoint.BEFORE_TOOL_CALL); }
            public CompletionStage<HookDecision> beforeToolCall(HookContext ctx, String tool, JsonNode args) {
                return CompletableFuture.completedFuture(check.check(ctx, tool, args));
            }
        };
    }

    public static AgentHook afterToolCall(String id, ResultChange change) {
        return new AgentHook() {
            public String id() { return id; }
            public Set<HookPoint> points() { return Set.of(HookPoint.AFTER_TOOL_CALL); }
            public CompletionStage<HookDecision> afterToolCall(HookContext ctx, String tool, JsonNode args, JsonNode result) {
                return CompletableFuture.completedFuture(change.change(ctx, tool, args, result));
            }
        };
    }

    public static AgentHook turnStart(String id, BiFunction<HookContext, JsonNode, HookDecision> f) {
        return new AgentHook() {
            public String id() { return id; }
            public Set<HookPoint> points() { return Set.of(HookPoint.TURN_START); }
            public CompletionStage<HookDecision> turnStart(HookContext ctx, JsonNode input) {
                return CompletableFuture.completedFuture(f.apply(ctx, input));
            }
        };
    }

    public static AgentHook beforeModelCall(String id, BiFunction<HookContext, ModelRequest, HookDecision> f) {
        return new AgentHook() {
            public String id() { return id; }
            public Set<HookPoint> points() { return Set.of(HookPoint.BEFORE_MODEL_CALL); }
            public CompletionStage<HookDecision> beforeModelCall(HookContext ctx, ModelRequest request) {
                return CompletableFuture.completedFuture(f.apply(ctx, request));
            }
        };
    }

    public static AgentHook beforeOutput(String id, BiFunction<HookContext, JsonNode, HookDecision> f) {
        return new AgentHook() {
            public String id() { return id; }
            public Set<HookPoint> points() { return Set.of(HookPoint.BEFORE_OUTPUT); }
            public CompletionStage<HookDecision> beforeOutput(HookContext ctx, JsonNode output) {
                return CompletableFuture.completedFuture(f.apply(ctx, output));
            }
        };
    }

    public static AgentHook turnEnd(String id, BiConsumer<HookContext, TurnResult> f) {
        return new AgentHook() {
            public String id() { return id; }
            public Set<HookPoint> points() { return Set.of(HookPoint.TURN_END); }
            public void turnEnd(HookContext ctx, TurnResult result) {
                f.accept(ctx, result);
            }
        };
    }
}
