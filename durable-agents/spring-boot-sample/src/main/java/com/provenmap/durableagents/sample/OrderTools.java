package com.provenmap.durableagents.sample;

import com.provenmap.durableagents.json.Description;
import com.provenmap.durableagents.tool.AgentTool;
import com.provenmap.durableagents.tool.ToolInvocation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

/** An ordinary service. Its public {@code @AgentTool} methods are the tools an agent may be given. */
@Service
public class OrderTools {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(OrderTools.class);

    private final JdbcTemplate jdbc;
    private final long lookupDelayMillis;

    public OrderTools(JdbcTemplate jdbc, @org.springframework.beans.factory.annotation.Value("${sample.lookup-delay:0}") long lookupDelayMillis) {
        this.jdbc = jdbc;
        this.lookupDelayMillis = lookupDelayMillis;
    }

    @AgentTool(description = "Looks up an order: item, total and status", readOnly = true)
    public Map<String, Object> lookupOrder(@Description("Order id, such as R-1042") String orderId) throws InterruptedException {
        log.info("Looking up order {}", orderId);
        // To see what happens when an instance stops in the middle of a call: --sample.lookup-delay=5000
        if (lookupDelayMillis > 0) Thread.sleep(lookupDelayMillis);
        return Map.of("orderId", orderId, "item", "Desk lamp", "total", 45, "status", "delivered");
    }

    /**
     * Runs in a transaction of the application's database. The key is the same on every retry of one call, so a
     * repeat after a crash finds the first refund and does not make a second.
     */
    @Transactional
    @AgentTool(description = "Refunds an order to the original payment method", idempotent = true)
    public Map<String, Object> issueRefund(@Description("Order id") String orderId,
                                           @Description("Amount to refund") double amount,
                                           ToolInvocation call) {
        jdbc.update("INSERT INTO refunds (idempotency_key, order_id, amount) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                call.idempotencyKey(), orderId, amount);
        return Map.of("orderId", orderId, "amount", amount, "status", "refunded");
    }
}
