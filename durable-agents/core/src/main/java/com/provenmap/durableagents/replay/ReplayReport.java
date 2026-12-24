package com.provenmap.durableagents.replay;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.internal.JsonSerializable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * The comparison a replay produces: per step, the recorded output, the new output, whether they match, and the
 * token and cost difference. A replay never creates business events and never calls a real tool.
 *
 * @param mode       STEP (each recorded model call asked again, one at a time) or RUN (the whole turn or workflow
 *                   re-run with recorded tool results, stopping where the runs diverge)
 * @param divergence where and how the new run turned off, or null
 */
public record ReplayReport(String id, String mode, String target, String model, String promptVersion,
                           Instant startedAt, Instant finishedAt, List<Step> steps, int matched, int compared,
                           boolean diverged, String divergence, long recordedTokens, long replayedTokens,
                           BigDecimal recordedCost, BigDecimal replayedCost, List<String> notes)
        implements JsonSerializable {

    /** @param kind model_call, tool_call, final_output or decision */
    public record Step(String ref, String kind, String turnId, JsonNode recorded, JsonNode replayed, boolean match,
                       String note, long recordedTokens, long replayedTokens, BigDecimal recordedCost,
                       BigDecimal replayedCost) implements JsonSerializable {}

    public boolean allMatch() {
        return !diverged && matched == compared;
    }
}
