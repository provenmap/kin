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
 * @param outcome    {@code DONE}, {@code NOT_DONE}, {@code REFUSED} (not allowed), or {@code FAILED} with the reason in
 *                   {@code detail}. {@link #STARTED} while the action runs; an entry that stays so is one whose
 *                   outcome could not be written
 * @param via        the principal's {@link Principal#via()}, such as {@code mcp}; null for the console and for
 *                   entries recorded before this field existed
 * @param checked    the target with the agent type, workflow, role and amount that scopes are checked against; null
 *                   for entries recorded before this field existed
 */
public record AuditEntry(String id, Instant at, String by, String action, String targetKind, String target,
                         String reason, JsonNode before, JsonNode after, String outcome, String detail, String via,
                         Target checked)
        implements JsonSerializable {

    /** The outcome of an entry written before its action runs. The entry with the same id that follows replaces it. */
    public static final String STARTED = "STARTED";

    public AuditEntry(String id, Instant at, String by, String action, String targetKind, String target,
                      String reason, JsonNode before, JsonNode after, String outcome, String detail, String via) {
        this(id, at, by, action, targetKind, target, reason, before, after, outcome, detail, via, null);
    }

    public AuditEntry(String id, Instant at, String by, String action, String targetKind, String target,
                      String reason, JsonNode before, JsonNode after, String outcome, String detail) {
        this(id, at, by, action, targetKind, target, reason, before, after, outcome, detail, null);
    }

    public AuditEntry {
        before = Json.orNull(before);
        after = Json.orNull(after);
    }

    /** The same entry once the action has ended. */
    AuditEntry ended(JsonNode after, String outcome, String detail) {
        return new AuditEntry(id, at, by, action, targetKind, target, reason, before, after, outcome, detail, via, checked);
    }

    /** The same entry with another state before and after, for a reader who may not see all of it. */
    AuditEntry withState(JsonNode before, JsonNode after) {
        return new AuditEntry(id, at, by, action, targetKind, target, reason, before, after, outcome, detail, via, checked);
    }

    /**
     * The target to check a reader's scope against. An entry without {@link #checked()} names its agent or workflow
     * only for some kinds; for the others, such as a task or an instance, no agent, workflow or role scope covers it.
     */
    Target scopeTarget() {
        if (checked != null) return checked;
        String id = target == null ? "" : target;
        return switch (targetKind == null ? "" : targetKind) {
            case "agent" -> Target.agent(id);
            case "workflow" -> Target.workflow(id);
            case "session", "turn" -> new Target(targetKind, id, id.split("/", 2)[0], null, null, null);
            default -> new Target(targetKind, id, null, null, null, null);
        };
    }
}
