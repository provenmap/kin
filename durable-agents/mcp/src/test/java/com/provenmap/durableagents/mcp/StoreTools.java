package com.provenmap.durableagents.mcp;

import com.provenmap.durableagents.tool.AgentTool;
import com.provenmap.durableagents.tool.ToolException;

import java.util.Map;

/** Tools a store might publish to outside agents. */
public class StoreTools {

    @AgentTool(description = "Price and stock of a product", readOnly = true)
    public Map<String, Object> productInfo(String sku) {
        if (sku.equals("missing")) throw ToolException.rejected("No product " + sku);
        return Map.of("sku", sku, "price", 12.5, "inStock", true);
    }

    @AgentTool(description = "Places a hold on stock", idempotent = true, scope = "orders:write")
    public Map<String, Object> holdStock(String sku, int quantity) {
        return Map.of("held", quantity, "sku", sku);
    }
}
