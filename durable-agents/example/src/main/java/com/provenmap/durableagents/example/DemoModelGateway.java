package com.provenmap.durableagents.example;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ModelGateway;
import com.provenmap.durableagents.model.ModelRequest;
import com.provenmap.durableagents.model.ModelResponse;
import com.provenmap.durableagents.model.ScriptedModelGateway;
import com.provenmap.durableagents.model.TokenListener;
import com.provenmap.durableagents.model.ToolCallRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.provenmap.durableagents.model.ScriptedModelGateway.callTool;
import static com.provenmap.durableagents.model.ScriptedModelGateway.hasToolResult;
import static com.provenmap.durableagents.model.ScriptedModelGateway.lastUserText;
import static com.provenmap.durableagents.model.ScriptedModelGateway.reply;
import static com.provenmap.durableagents.model.ScriptedModelGateway.toolResult;

/**
 * A stand-in model so the example runs without a model server or API key. It answers from fixed rules, takes a
 * moment to "think", and streams its text, so the viewer shows what a real model call looks like.
 *
 * <p>Two model names: {@code demo} and {@code demo-v2}. They differ in one rule (which changed-mind returns are
 * refundable), so replaying a recorded run against {@code demo-v2} shows a difference in the replay view.
 */
final class DemoModelGateway implements ModelGateway {

    private static final Pattern ORDER = Pattern.compile("\\b[A-Z]{1,3}-\\d{2,6}\\b");

    @Override
    public CompletionStage<ModelResponse> call(ModelRequest request, TokenListener listener) {
        ModelResponse response = answer(request);
        long thinkMs = 350 + ThreadLocalRandom.current().nextLong(700);
        CompletableFuture<ModelResponse> out = new CompletableFuture<>();
        String text = response.text() == null ? "" : response.text();
        var delayed = CompletableFuture.delayedExecutor(thinkMs, TimeUnit.MILLISECONDS);
        delayed.execute(() -> stream(text, 0, listener, out, response));
        return out;
    }

    private void stream(String text, int from, TokenListener listener, CompletableFuture<ModelResponse> out, ModelResponse r) {
        if (from >= text.length() || r.hasToolCalls()) {
            out.complete(r);
            return;
        }
        int to = Math.min(text.length(), from + 7);
        try {
            listener.onToken(text.substring(from, to));
        } catch (RuntimeException ignored) {
            // The listener is best effort.
        }
        CompletableFuture.delayedExecutor(25, TimeUnit.MILLISECONDS).execute(() -> stream(text, to, listener, out, r));
    }

    private ModelResponse answer(ModelRequest r) {
        String system = r.messages().isEmpty() ? "" : r.messages().get(0).content();
        if (system.startsWith("You summarise")) return reply(r, "Earlier, the customer asked about an order and got an answer.");
        if (system.startsWith("You approve")) return approve(r);
        if (system.startsWith("You plan")) return plan(r);
        if (system.startsWith("You track parcels")) return track(r);
        if (r.outputSchema() != null) return classify(r);
        return assist(r);
    }

    /** returns-classifier: reads {orderId, reason, amount} and answers with JSON. */
    private ModelResponse classify(ModelRequest r) {
        // The request is the last user message that is JSON; a later one may be the runtime's feedback.
        JsonNode in = Json.object();
        for (var msg : r.messages()) {
            if (msg.role() == com.provenmap.durableagents.model.Role.USER && msg.content() != null && msg.content().strip().startsWith("{")) {
                try {
                    in = Json.parseLenient(msg.content());
                } catch (RuntimeException ignored) {
                    // Not JSON after all.
                }
            }
        }
        String orderId = in.path("orderId").asText("");
        String reason = in.path("reason").asText("").toLowerCase();
        double amount = in.path("amount").asDouble();
        String category = reason.matches(".*(damag|broken|crack|scratch|shatter).*") ? "damaged"
                : reason.matches(".*(wrong|different|size|colour|color).*") ? "wrong_item"
                : reason.matches(".*(late|never arrived|lost).*") ? "late_delivery"
                : "changed_mind";

        // Investigate first. What the classifier checks depends on the reason and the amount, so the path differs
        // from return to return: no checks, one, two in sequence, or two at once.
        JsonNode order = result(r, "lookup_order");
        JsonNode tracking = result(r, "carrier_tracking");
        switch (category) {
            case "damaged" -> {
                if (amount > 60 && order == null && tracking == null) {
                    return callTools(r, "A high-value damage claim: checking the order and the carrier's record together.",
                            Map.of("lookup_order", Map.of("orderId", orderId), "carrier_tracking", Map.of("orderId", orderId)));
                }
                if (amount > 20 && tracking == null) {
                    return callTool(r, "Checking whether the carrier recorded damage.", "carrier_tracking", Map.of("orderId", orderId));
                }
            }
            case "late_delivery" -> {
                if (tracking == null) {
                    return callTool(r, "Checking the delivery date with the carrier.", "carrier_tracking", Map.of("orderId", orderId));
                }
            }
            case "wrong_item" -> {
                if (order == null) return callTool(r, "Looking up what was ordered.", "lookup_order", Map.of("orderId", orderId));
                if (result(r, "warehouse_stock_level") == null) {
                    return callTool(r, "Checking whether a replacement is in stock.", "warehouse_stock_level",
                            Map.of("sku", order.path("sku").asText()));
                }
            }
            default -> {
                if (order == null) return callTool(r, "Looking up the order and its customer.", "lookup_order", Map.of("orderId", orderId));
                if (result(r, "return_history") == null) {
                    return callTool(r, "Checking how often this customer returns things.", "return_history",
                            Map.of("customerId", order.path("customer").asText()));
                }
            }
        }

        boolean firstTry = r.messages().stream().noneMatch(m -> m.content() != null && m.content().contains("Reply again"));
        // Orders ending in 7 get a chatty first answer, to show output validation asking the model again.
        if ("demo".equals(r.model()) && orderId.endsWith("7") && firstTry) {
            return reply(r, "This looks like a damaged item to me, so I would refund it.");
        }
        double changedMindLimit = "demo-v2".equals(r.model()) ? 60 : 30;
        boolean refundable;
        String why;
        switch (category) {
            case "damaged" -> {
                refundable = true;
                why = tracking == null ? "Low-value damage claim, refunded without checks."
                        : tracking.path("damageRecorded").asBoolean() ? "The carrier recorded damage in transit."
                        : "No damage on the carrier's record; refunded on the customer's report.";
            }
            case "late_delivery" -> {
                int late = tracking.path("daysLate").asInt();
                refundable = late > 0;
                why = late > 0 ? "Delivered " + late + " days late." : "The carrier shows an on-time delivery.";
            }
            case "wrong_item" -> {
                refundable = true;
                int units = result(r, "warehouse_stock_level").path("units").asInt();
                why = "Wrong item sent" + (units > 0 ? "; a replacement is in stock." : "; no replacement in stock.");
            }
            default -> {
                int returns = result(r, "return_history").path("returnsLast90Days").asInt();
                refundable = returns < 4 && amount <= changedMindLimit;
                why = returns >= 4 ? "Changed mind, and " + returns + " returns in 90 days."
                        : refundable ? "Changed mind, low value." : "Changed mind, above the no-questions limit.";
            }
        }
        return reply(r, Json.write(Json.object().put("category", category).put("refundable", refundable).put("reason", why)));
    }

    /** The last user message that is a JSON object. */
    private static JsonNode jsonInput(ModelRequest r) {
        JsonNode in = Json.object();
        for (var msg : r.messages()) {
            if (msg.role() == com.provenmap.durableagents.model.Role.USER && msg.content() != null && msg.content().strip().startsWith("{")) {
                try {
                    in = Json.parseLenient(msg.content());
                } catch (RuntimeException ignored) {
                    // Not JSON after all.
                }
            }
        }
        return in;
    }

    /** refund-approver: takes the returns desk's task when the assignment policy lets an agent have it. */
    private ModelResponse approve(ModelRequest r) {
        JsonNode in = jsonInput(r);
        double amount = in.path("amount").asDouble();
        String category = in.path("category").asText("");
        boolean ok = !"changed_mind".equals(category);
        return reply(r, Json.write(Json.object().put("decision", ok ? "APPROVE" : "REJECT")
                .put("note", ok ? "A " + category.replace('_', ' ') + " claim of " + (int) amount + ", within my limit."
                        : "Changed-mind returns above the no-questions limit go back to the customer.")));
    }

    /**
     * returns-planner: checks the order and the stock, then writes a plan. In stock: reserve a replacement and tell
     * the customer. Out of stock, or asked again after a failed plan: refund and tell the customer.
     */
    private ModelResponse plan(ModelRequest r) {
        JsonNode in = jsonInput(r);
        String orderId = in.path("input").path("orderId").asText("");
        double amount = in.path("input").path("amount").asDouble();
        JsonNode order = result(r, "lookup_order");
        if (order == null) return callTool(r, "Looking up what was ordered.", "lookup_order", Map.of("orderId", orderId));
        String sku = order.path("sku").asText();
        JsonNode stock = result(r, "warehouse_stock_level");
        if (stock == null) return callTool(r, "Checking whether a replacement is in stock.", "warehouse_stock_level", Map.of("sku", sku));
        boolean replace = stock.path("units").asInt() > 0 && !in.has("feedback");
        String plan = replace ? """
                {"start":"reserve","nodes":[
                  {"id":"reserve","type":"tool","name":"Reserve a replacement","tool":"reserve_replacement","input":"{'orderId': input.orderId, 'sku': '%s'}","next":"tell"},
                  {"id":"tell","type":"tool","name":"Tell the customer","tool":"notify_customer","input":"{'orderId': input.orderId, 'message': 'The right item is on its way today. Please send the wrong one back with the label.'}","next":"end"},
                  {"id":"end","type":"end","name":"Replacement sent","result":"{'outcome': 'replacement', 'reservation': state.reserve.reservationId}"}]}"""
                .formatted(sku) : """
                {"start":"refund","nodes":[
                  {"id":"refund","type":"tool","name":"Refund the order","tool":"issue_refund","input":"{'orderId': input.orderId, 'amount': %s}","next":"tell"},
                  {"id":"tell","type":"tool","name":"Tell the customer","tool":"notify_customer","input":"{'orderId': input.orderId, 'message': 'No replacement is in stock, so we have refunded you. Please send the item back with the label.'}","next":"end"},
                  {"id":"end","type":"end","name":"Refunded","result":"{'outcome': 'refunded', 'refundId': state.refund.refundId}"}]}"""
                .formatted(amount == Math.floor(amount) ? String.valueOf((long) amount) : String.valueOf(amount));
        return reply(r, plan.strip());
    }

    /** A tool's result anywhere in the conversation, so feedback from output validation does not repeat the checks. */
    private static JsonNode result(ModelRequest r, String tool) {
        String text = toolResult(r, tool);
        return text == null ? null : Json.parseLenient(text);
    }

    /** Several tool calls in one response; the agent runs them side by side. */
    private static ModelResponse callTools(ModelRequest r, String reasoning, Map<String, Object> calls) {
        List<ToolCallRequest> list = new ArrayList<>();
        new java.util.TreeMap<>(calls).forEach((tool, args) ->
                list.add(new ToolCallRequest("call-" + r.messages().size() + "-" + tool, tool, Json.toJson(args))));
        return new ModelResponse(reasoning, list, ScriptedModelGateway.estimateUsage(r, reasoning), r.model());
    }

    /** carrier-desk: reads the carrier's tracking record and says where the parcel is. */
    private ModelResponse track(ModelRequest r) {
        Matcher m = ORDER.matcher(lastUserText(r));
        if (!m.find()) return reply(r, "I need an order number to track a parcel.");
        String orderId = m.group();
        JsonNode tracking = result(r, "carrier_tracking");
        if (tracking == null) {
            return callTool(r, "Reading the carrier's record.", "carrier_tracking", Map.of("orderId", orderId));
        }
        var events = tracking.path("events");
        String last = events.size() == 0 ? "no tracking events yet" : events.get(events.size() - 1).asText();
        return reply(r, "the carrier's record says " + last + (tracking.path("damageRecorded").asBoolean()
                ? ", and it recorded damage in transit." : "."));
    }

    /** returns-assistant: looks the order up, asks the carrier desk where a parcel is, checks stock through MCP, and
     *  refunds when asked. */
    private ModelResponse assist(ModelRequest r) {
        String text = lastUserText(r);
        Matcher m = ORDER.matcher(text);
        String orderId = m.find() ? m.group() : null;
        String lower = text.toLowerCase();
        if (orderId == null) return reply(r, "Could you tell me your order number? It looks like R-1042.");
        if (!hasToolResult(r, "lookup_order")) {
            return callTool(r, "I need the order details first.", "lookup_order", Map.of("orderId", orderId));
        }
        JsonNode order = Json.parse(toolResult(r, "lookup_order"));
        if (lower.contains("where is")) {
            // The carrier desk is another agent: asking it is an agent call, recorded on both sides.
            if (!hasToolResult(r, "ask_carrier_desk")) {
                return callTool(r, "The carrier desk knows where parcels are.", "ask_carrier_desk",
                        Map.of("request", "Where is the parcel for order " + orderId + "?"));
            }
            return reply(r, "Your " + order.path("item").asText() + " (order " + orderId + "): "
                    + toolResult(r, "ask_carrier_desk").replaceAll("^\"|\"$", "").strip());
        }
        if (lower.contains("stock") || lower.contains("replacement")) {
            if (!hasToolResult(r, "warehouse_stock_level")) {
                return callTool(r, "Checking the warehouse.", "warehouse_stock_level", Map.of("sku", order.path("sku").asText()));
            }
            JsonNode stock = Json.parse(toolResult(r, "warehouse_stock_level"));
            int units = stock.path("units").asInt();
            return reply(r, units > 0
                    ? "Good news: we have " + units + " of the " + order.path("item").asText() + " in stock, so a replacement can ship today."
                    : "The " + order.path("item").asText() + " is out of stock; the warehouse expects more in "
                    + stock.path("restockDays").asInt() + " days.");
        }
        if (lower.contains("refund")) {
            if (!hasToolResult(r, "issue_refund")) {
                return callTool(r, "The customer reports a problem with a delivered order; refunding the full amount.",
                        "issue_refund", Map.of("orderId", orderId, "amount", order.path("total").asDouble()));
            }
            String result = toolResult(r, "issue_refund");
            if (result.contains("rejected")) {
                return reply(r, "I'm sorry, I can't refund " + orderId + " right now. A colleague will look at it and get back to you.");
            }
            return reply(r, "Done: I've refunded " + order.path("total").asText() + " for your " + order.path("item").asText()
                    + " (order " + orderId + "). It reaches your account in 3 to 5 days.");
        }
        return reply(r, "Your " + order.path("item").asText() + " (order " + orderId + ") was " + order.path("status").asText()
                + ". Is there anything else I can help with?");
    }

}
