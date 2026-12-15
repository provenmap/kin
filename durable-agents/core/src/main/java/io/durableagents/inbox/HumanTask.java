package io.durableagents.inbox;

import io.durableagents.approval.Decision;
import io.durableagents.internal.JsonSerializable;

import java.time.Instant;
import java.util.List;

/**
 * Something waiting for a person: an approval, a proposal, a tool call whose outcome is unknown,
 * or a workflow's human task node. The details (arguments, reasons) are in the payload store,
 * so the task itself holds no personal data.
 *
 * @param source      who opened it, for example {@code agent:customer-service/session-7}
 * @param detailsRef  payload id of the details shown to the person
 */
public record HumanTask(String taskId, Kind kind, String role, String title, String detailsRef, String subjectId,
                        String source, Instant createdAt, Instant deadline, List<Decision.Kind> allowedDecisions)
        implements JsonSerializable {

    public enum Kind {
        /** An agent's tool call waiting for approval. */
        APPROVAL,
        /** An agent's proposed action, which a person performs. */
        PROPOSAL,
        /** A tool call that started before a crash and may or may not have taken effect. */
        OUTCOME_UNKNOWN,
        /** A workflow's human task node. */
        WORKFLOW_TASK
    }

    public HumanTask withRole(String newRole, Instant newDeadline) {
        return new HumanTask(taskId, kind, newRole, title, detailsRef, subjectId, source, createdAt, newDeadline,
                allowedDecisions);
    }
}
