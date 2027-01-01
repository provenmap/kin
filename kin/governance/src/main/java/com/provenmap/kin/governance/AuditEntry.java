package com.provenmap.kin.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.kin.internal.JsonSerializable;
import com.provenmap.kin.json.Json;

import java.time.Instant;

/**
 * One control action: who did what to which target, why, and the state before and after.
 *
 * @param action     the {@link ControlAction} name, such as {@code PAUSE_AGENT}
 * @param targetKind agent, session, turn, task, workflow, instance, step, trigger, robot, policy or subject
 * @param outcome    {@code DONE}, {@code REFUSED} (not allowed), or {@code FAILED} with the reason in {@code detail}
 * @param via        the principal's {@link Principal#via()}, such as {@code mcp}; null for the console and for
 *                   entries recorded before this field existed
 */
public record AuditEntry(String id, Instant at, String by, String action, String targetKind, String target,
                         String reason, JsonNode before, JsonNode after, String outcome, String detail, String via)
        implements JsonSerializable {

    public AuditEntry(String id, Instant at, String by, String action, String targetKind, String target,
                      String reason, JsonNode before, JsonNode after, String outcome, String detail) {
        this(id, at, by, action, targetKind, target, reason, before, after, outcome, detail, null);
    }

    public AuditEntry {
        before = Json.orNull(before);
        after = Json.orNull(after);
    }
}
