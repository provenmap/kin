package com.provenmap.durableagents.example;

import com.provenmap.durableagents.json.Description;
import com.provenmap.durableagents.tool.AgentTool;
import com.provenmap.durableagents.tool.ToolInvocation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The store's own tools, written as plain Java methods. In a real application these would call domain commands;
 * here they keep a little state in memory so the demo can show idempotency.
 */
public class ReturnsTools {

    static final String[] ITEMS = {"Ceramic vase", "Desk lamp", "Linen shirt", "Hiking boots", "Coffee grinder",
            "Wool blanket", "Bluetooth speaker", "Cast-iron pan"};

    private final Map<String, Map<String, Object>> refunds = new ConcurrentHashMap<>();
    private final AtomicInteger refundSeq = new AtomicInteger(1000);
    final AtomicInteger refundCalls = new AtomicInteger();

    /** The order behind an id. Orders are made up from the id, so every node answers the same. */
    static Map<String, Object> order(String orderId) {
        int h = Math.abs(orderId.hashCode());
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("orderId", orderId);
        o.put("item", ITEMS[h % ITEMS.length]);
        o.put("sku", "SKU-" + (100 + h % 37));
        o.put("total", 15 + (h % 11) * 10);
        o.put("status", "delivered");
        o.put("customer", "C-" + (h % 900 + 100));
        return o;
    }

    @AgentTool(description = "Looks up an order: item, SKU, total and delivery status", readOnly = true)
    public Map<String, Object> lookupOrder(@Description("Order id, such as R-1042") String orderId) {
        return order(orderId);
    }

    @AgentTool(description = "The carrier's tracking record for an order: whether damage or a late delivery was recorded",
            readOnly = true)
    public Map<String, Object> carrierTracking(@Description("Order id, such as R-1042") String orderId) {
        int h = Math.abs((orderId + "/tracking").hashCode());
        boolean damage = h % 3 == 0;
        int daysLate = h % 4 == 0 ? 1 + h % 5 : 0;
        List<String> events = new ArrayList<>(List.of("collected", "in transit"));
        if (damage) events.add("parcel damaged in transit");
        events.add(daysLate > 0 ? "delivered " + daysLate + " days late" : "delivered on time");
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("orderId", orderId);
        r.put("events", events);
        r.put("damageRecorded", damage);
        r.put("daysLate", daysLate);
        return r;
    }

    @AgentTool(description = "How many returns a customer made in the last 90 days", readOnly = true)
    public Map<String, Object> returnHistory(@Description("Customer id from the order, such as C-381") String customerId) {
        int returns = Math.abs((customerId + "/returns").hashCode()) % 6;
        return Map.of("customerId", customerId, "returnsLast90Days", returns);
    }

    @AgentTool(description = "Refunds an order to the original payment method", idempotent = true, scope = "refunds")
    public Map<String, Object> issueRefund(@Description("Order id") String orderId,
                                           @Description("Amount to refund") double amount, ToolInvocation inv) {
        refundCalls.incrementAndGet();
        // The idempotency key makes a retried call return the first refund instead of paying twice.
        return refunds.computeIfAbsent(inv.idempotencyKey(), k -> {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("refundId", "RF-" + refundSeq.incrementAndGet());
            r.put("orderId", orderId);
            r.put("amount", amount);
            r.put("status", "refunded");
            return r;
        });
    }

    @AgentTool(description = "Reverses a refund that was issued by mistake", idempotent = true, scope = "refunds")
    public Map<String, Object> reverseRefund(String orderId, String refundId) {
        return Map.of("orderId", orderId, "refundId", refundId == null ? "" : refundId, "status", "reversed");
    }

    @AgentTool(description = "Reserves a replacement unit of a SKU for an order, to ship today", idempotent = true)
    public Map<String, Object> reserveReplacement(@Description("Order id") String orderId, @Description("SKU to reserve") String sku) {
        return Map.of("orderId", orderId, "sku", sku, "reservationId", "RS-" + Math.abs((orderId + sku).hashCode() % 100000));
    }

    /** The plan's undo step for {@code reserve_replacement}; it gets the same arguments. */
    @AgentTool(description = "Releases the replacement unit reserved for an order", idempotent = true)
    public Map<String, Object> releaseReplacement(@Description("Order id") String orderId, @Description("SKU that was reserved") String sku) {
        return Map.of("orderId", orderId, "sku", sku == null ? "" : sku, "status", "released");
    }

    @AgentTool(description = "Sends the customer a message about their order", idempotent = true)
    public Map<String, Object> notifyCustomer(String orderId, String message) {
        return Map.of("orderId", orderId, "sent", true, "chars", message.length());
    }
}
