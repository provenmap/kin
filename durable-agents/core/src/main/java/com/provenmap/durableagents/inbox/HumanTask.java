package com.provenmap.durableagents.inbox;

import com.provenmap.durableagents.approval.Decision;
import com.provenmap.durableagents.internal.JsonSerializable;
import com.provenmap.durableagents.participant.ParticipantId;

import java.time.Instant;
import java.util.List;

/**
 * Something waiting for a person: an approval, a proposal, a tool call whose outcome is unknown,
 * or a workflow's human task node. The details (arguments, reasons) are in the payload store,
 * so the task itself holds no personal data.
 *
 * @param source      who opened it, for example {@code agent:customer-service/session-7}
 * @param detailsRef  payload id of the details shown to the person
 * @param assignee    the participant the task is offered to, or null when it waits in the role's inbox
 */
public record HumanTask(String taskId, Kind kind, String role, String title, String detailsRef, String subjectId,
                        String source, Instant createdAt, Instant deadline, List<Decision.Kind> allowedDecisions,
                        ParticipantId assignee)
        implements JsonSerializable {

    /** A task for a role, not yet offered to anyone. */
    public HumanTask(String taskId, Kind kind, String role, String title, String detailsRef, String subjectId,
                     String source, Instant createdAt, Instant deadline, List<Decision.Kind> allowedDecisions) {
        this(taskId, kind, role, title, detailsRef, subjectId, source, createdAt, deadline, allowedDecisions, null);
    }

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
                allowedDecisions, null);
    }

    public HumanTask withAssignee(ParticipantId who, Instant newDeadline) {
        return new HumanTask(taskId, kind, role, title, detailsRef, subjectId, source, createdAt, newDeadline,
                allowedDecisions, who);
    }

    /** The inbox the task waits in: {@code person|p-381} when assigned, otherwise {@code role|finance}. */
    public String inboxId() {
        return assignee != null ? Inboxes.of(assignee) : Inboxes.role(role);
    }
}
