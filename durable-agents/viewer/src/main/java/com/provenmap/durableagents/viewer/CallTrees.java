package com.provenmap.durableagents.viewer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.replay.Replay;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/**
 * One turn's calls, from the journal: its model calls, tool calls and calls to other agents, each with its start,
 * finish, status, tokens and cost, and for an agent call the called turn's own calls, down the chain. A hand-off
 * shows as the session the conversation moved to. The page draws it as a call tree and a waterfall.
 */
final class CallTrees {

    static final int MAX_DEPTH = 4;

    private final Function<String, CompletionStage<JsonNode>> events;

    CallTrees(Function<String, CompletionStage<JsonNode>> events) {
        this.events = events;
    }

    CompletionStage<JsonNode> tree(String agentType, String sessionId, String turnId) {
        return turn(agentType, sessionId, turnId, 0).thenApply(o -> o);
    }

    private CompletionStage<ObjectNode> turn(String agentType, String sessionId, String turnId, int depth) {
        return events.apply(Replay.PersistenceIds.session(agentType, sessionId)).thenCompose(all -> {
            ObjectNode out = Json.object().put("agentType", agentType).put("sessionId", sessionId).put("turnId", turnId)
                    .put("status", "running");
            Map<String, ObjectNode> models = new LinkedHashMap<>();
            Map<String, ObjectNode> tools = new LinkedHashMap<>();
            ArrayNode items = out.putArray("items");
            List<CompletableFuture<Void>> children = new ArrayList<>();
            BigDecimal delegated = BigDecimal.ZERO;
            for (JsonNode e : all) {
                if (!turnId.equals(e.path("turnId").asText(null))) continue;
                String at = e.path("at").asText(null);
                switch (e.path("type").asText()) {
                    case "TurnStarted" -> out.put("startedAt", at).put("model", e.path("model").asText(null))
                            .put("agentVersion", e.path("agentVersion").asText(null));
                    case "ModelCallStarted" -> {
                        ObjectNode m = models.get(e.path("callId").asText());
                        if (m == null) {
                            m = items.addObject().put("kind", "model").put("name", e.path("model").asText("model"))
                                    .put("startedAt", at).put("status", "running").put("attempts", 1);
                            models.put(e.path("callId").asText(), m);
                        } else {
                            m.put("attempts", m.path("attempts").asInt(1) + 1).put("status", "running");
                        }
                    }
                    case "ModelCallFinished" -> {
                        ObjectNode m = models.get(e.path("callId").asText());
                        if (m != null) {
                            m.put("finishedAt", at).put("status", "finished").put("name", e.path("model").asText(m.path("name").asText()))
                                    .put("tokens", e.path("inputTokens").asLong() + e.path("outputTokens").asLong())
                                    .put("cost", e.path("cost").asText("0"));
                        }
                    }
                    case "ModelCallFailed" -> {
                        ObjectNode m = models.get(e.path("callId").asText());
                        if (m != null) {
                            boolean again = e.path("willRetry").asBoolean() || e.path("switchToFallback").asBoolean();
                            m.put("status", again ? "retrying" : "failed").put("note", e.path("errorKind").asText(""));
                            if (!again) m.put("finishedAt", at);
                        }
                    }
                    case "ToolCallStarted" -> {
                        String id = e.path("toolCallId").asText();
                        ObjectNode t = tools.get(id);
                        if (t == null) {
                            t = items.addObject().put("kind", "tool").put("name", e.path("tool").asText())
                                    .put("startedAt", at).put("status", "running");
                            tools.put(id, t);
                        }
                        t.put("attempts", e.path("attempt").asInt(0) + 1);
                    }
                    case "ToolCallFinished" -> {
                        ObjectNode t = tools.get(e.path("toolCallId").asText());
                        if (t != null) t.put("finishedAt", at).put("status", e.path("isError").asBoolean() ? "error" : "finished");
                    }
                    case "ToolCallFailed" -> {
                        ObjectNode t = tools.get(e.path("toolCallId").asText());
                        if (t != null) {
                            boolean again = e.path("willRetry").asBoolean();
                            t.put("status", again ? "retrying" : "failed").put("note", e.path("kind").asText(""));
                            if (!again) t.put("finishedAt", at);
                        }
                    }
                    case "ApprovalRequested" -> {
                        ObjectNode t = tools.get(e.path("toolCallId").asText());
                        if (t == null) {
                            t = items.addObject().put("kind", "tool").put("name", e.path("tool").asText())
                                    .put("startedAt", at).put("status", "waiting");
                            tools.put(e.path("toolCallId").asText(), t);
                        }
                        t.put("approval", e.path("role").asText(""));
                    }
                    case "AgentCallStarted" -> {
                        String id = e.path("toolCallId").asText();
                        ObjectNode a = tools.get(id);
                        if (a == null) {
                            a = items.addObject();
                            tools.put(id, a);
                        }
                        a.put("kind", "agent").put("name", e.path("agentType").asText()).put("tool", e.path("tool").asText())
                                .put("mode", e.path("mode").asText("CALL")).put("startedAt", at).put("status", "running")
                                .put("sessionId", e.path("sessionId").asText()).put("childTurnId", e.path("childTurnId").asText())
                                .put("callId", e.path("callId").asText());
                        if (depth + 1 < MAX_DEPTH) {
                            ObjectNode slot = a;
                            children.add(turn(e.path("agentType").asText(), e.path("sessionId").asText(),
                                    e.path("childTurnId").asText(), depth + 1)
                                    .thenAccept(child -> slot.set("child", child))
                                    .exceptionally(err -> null).toCompletableFuture());
                        }
                    }
                    case "AgentResultArrived" -> {
                        for (ObjectNode a : tools.values()) {
                            String callId = e.path("callId").asText();
                            if ("agent".equals(a.path("kind").asText())
                                    && (callId.equals(a.path("callId").asText()) || callId.equals(a.path("childTurnId").asText()))) {
                                a.put("finishedAt", at).put("status", "finished");
                            }
                        }
                    }
                    case "DelegatedCostAdded" -> {
                        delegated = delegated.add(e.path("cost").decimalValue());
                        ObjectNode a = tools.get(e.path("toolCallId").asText());
                        if (a != null) a.put("cost", e.path("cost").asText("0"))
                                .put("tokens", e.path("inputTokens").asLong() + e.path("outputTokens").asLong());
                    }
                    case "TurnHandedOff" -> {
                        out.put("status", "handed off").put("finishedAt", at);
                        out.putObject("handedOffTo").put("agentType", e.path("agentType").asText())
                                .put("sessionId", e.path("sessionId").asText()).put("turnId", e.path("childTurnId").asText());
                        ObjectNode a = tools.get(e.path("toolCallId").asText());
                        if (a != null) a.put("kind", "agent").put("mode", "HANDOFF").put("name", e.path("agentType").asText())
                                .put("finishedAt", at).put("status", "handed off");
                    }
                    case "TurnCompleted", "TurnFailed", "TurnCancelled" -> {
                        String kind = e.path("type").asText();
                        out.put("status", kind.equals("TurnCompleted") ? "completed" : kind.equals("TurnFailed") ? "failed" : "cancelled")
                                .put("finishedAt", at).put("tokens", e.path("inputTokens").asLong() + e.path("outputTokens").asLong())
                                .put("cost", e.path("cost").asText("0"));
                    }
                    default -> { }
                }
            }
            // A call still open when its turn ended finished with the turn.
            for (JsonNode it : items) {
                if (!it.has("finishedAt") && out.has("finishedAt") && !"running".equals(out.path("status").asText())) {
                    ((ObjectNode) it).put("finishedAt", out.path("finishedAt").asText());
                }
            }
            if (delegated.signum() > 0) out.put("delegatedCost", delegated.toPlainString());
            return CompletableFuture.allOf(children.toArray(CompletableFuture[]::new)).thenApply(v -> {
                // An agent call is done when its called turn is.
                for (JsonNode it : items) {
                    JsonNode child = it.get("child");
                    if (child != null && child.has("finishedAt") && !it.has("finishedAt")) {
                        ((ObjectNode) it).put("finishedAt", child.path("finishedAt").asText())
                                .put("status", child.path("status").asText());
                    }
                }
                return out;
            });
        });
    }
}
