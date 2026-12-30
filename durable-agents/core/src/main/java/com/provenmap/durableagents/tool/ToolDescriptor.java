package com.provenmap.durableagents.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.model.ToolSpec;

/**
 * What every tool declares.
 *
 * @param readOnly   true if the tool only reads; read-only tools never need approval, and a call whose outcome
 *                   is unknown is made again
 * @param idempotent true if the receiver ignores a repeated idempotency key; only then is a call
 *                   whose outcome is unknown retried automatically (durability rule 3)
 * @param scope      the permission scope a caller needs, or null for none
 */
public record ToolDescriptor(String name, String description, JsonNode inputSchema, JsonNode outputSchema,
                             boolean readOnly, boolean idempotent, String scope) {

    /**
     * True if a call whose outcome is unknown, after a crash or a timeout, can be made again without asking a
     * person: the tool only reads, or its receiver ignores a repeated idempotency key.
     */
    public boolean repeatable() {
        return readOnly || idempotent;
    }

    public ToolSpec toSpec() {
        return new ToolSpec(name, description, inputSchema);
    }

    public ToolDescriptor withName(String newName) {
        return new ToolDescriptor(newName, description, inputSchema, outputSchema, readOnly, idempotent, scope);
    }
}
