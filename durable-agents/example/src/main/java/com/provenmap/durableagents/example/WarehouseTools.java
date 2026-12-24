package com.provenmap.durableagents.example;

import com.provenmap.durableagents.json.Description;
import com.provenmap.durableagents.tool.AgentTool;

import java.util.Map;

/**
 * The warehouse's tools. The example serves them from an MCP endpoint, as a separate warehouse service would, and
 * the runtime reaches them through its MCP client like any other MCP server.
 */
public class WarehouseTools {

    @AgentTool(description = "Units in stock for a SKU, from the warehouse's MCP server", readOnly = true)
    public Map<String, Object> stockLevel(@Description("SKU, such as SKU-112") String sku) {
        int units = Math.abs(sku.hashCode()) % 9;
        return Map.of("sku", sku, "units", units, "restockDays", units == 0 ? 6 : 0);
    }

    @AgentTool(description = "Creates a prepaid return label for an order, on the warehouse's MCP server", idempotent = true)
    public Map<String, Object> createReturnLabel(@Description("Order id") String orderId) {
        return Map.of("orderId", orderId, "labelId", "LBL-" + Math.abs(orderId.hashCode() % 100000), "carrier", "demo-carrier");
    }
}
