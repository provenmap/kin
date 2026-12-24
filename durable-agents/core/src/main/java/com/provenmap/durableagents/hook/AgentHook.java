package com.provenmap.durableagents.hook;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.agent.TurnResult;
import com.provenmap.durableagents.approval.Decision;
import com.provenmap.durableagents.model.ModelRequest;
import com.provenmap.durableagents.model.ModelResponse;

import java.time.Duration;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Checks or changes what happens at fixed points of a turn. Hooks come from an agent's definition, its profiles and
 * its skills. "Before" hooks run from the most general to the most specific; "after" hooks the other way round.
 *
 * <p>A hook may run again after a node failure, so it must not have effects outside the turn. Every change it makes
 * is recorded (a {@code HookApplied} event), so a replay sees what the original run saw.
 *
 * <p>Implement only the points the hook cares about and name them in {@link #points()}.
 */
public interface AgentHook {

    String id();

    default String version() {
        return "1";
    }

    /** The points this hook runs at. */
    Set<HookPoint> points();

    /** How long one call of the hook may take; a hook that takes longer counts as failed. */
    default Duration timeout() {
        return Duration.ofSeconds(2);
    }

    /** Whether a failure at {@code point} stops the action (true) or is ignored (false). */
    default boolean failsClosed(HookPoint point) {
        return point.failsClosedByDefault();
    }

    default CompletionStage<HookDecision> turnStart(HookContext ctx, JsonNode input) {
        return done();
    }

    default CompletionStage<HookDecision> beforeModelCall(HookContext ctx, ModelRequest request) {
        return done();
    }

    default CompletionStage<HookDecision> afterModelCall(HookContext ctx, ModelResponse response) {
        return done();
    }

    default CompletionStage<HookDecision> beforeToolCall(HookContext ctx, String tool, JsonNode args) {
        return done();
    }

    default CompletionStage<HookDecision> afterToolCall(HookContext ctx, String tool, JsonNode args, JsonNode result) {
        return done();
    }

    default CompletionStage<HookDecision> beforeOutput(HookContext ctx, JsonNode output) {
        return done();
    }

    default void turnEnd(HookContext ctx, TurnResult result) {}

    default void approvalDecided(HookContext ctx, String tool, Decision decision) {}

    default void skillLoaded(HookContext ctx, String skillId) {}

    static CompletionStage<HookDecision> done() {
        return CompletableFuture.completedFuture(HookDecision.proceed());
    }

    static Set<HookPoint> at(HookPoint first, HookPoint... rest) {
        return EnumSet.of(first, rest);
    }
}
