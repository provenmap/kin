package quickstart;

import com.provenmap.durableagents.json.Description;
import com.provenmap.durableagents.tool.AgentTool;
import com.provenmap.durableagents.tool.ToolInvocation;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class OrderTools {

    private final Map<String, Map<String, Object>> refunds = new ConcurrentHashMap<>();

    @AgentTool(description = "Looks up an order: item, total and status", readOnly = true)
    public Map<String, Object> lookupOrder(@Description("Order id, such as R-1042") String orderId) {
        return Map.of("orderId", orderId, "item", "Desk lamp", "total", 45, "status", "delivered");
    }

    @AgentTool(description = "Refunds an order to the original payment method", idempotent = true)
    public Map<String, Object> issueRefund(@Description("Order id") String orderId,
                                           @Description("Amount to refund") double amount,
                                           ToolInvocation call) {
        // The key is the same on every retry of this call, so a repeat returns the first refund.
        return refunds.computeIfAbsent(call.idempotencyKey(),
                key -> Map.of("orderId", orderId, "amount", amount, "status", "refunded"));
    }
}
