package com.provenmap.kin.governance;

/** Every action {@link Governance} offers, with the role it needs and whether a reason is required. */
public enum ControlAction {
    VIEW(ConsoleRole.VIEWER, false),
    /** Opened a task and was shown its arguments, results and details. */
    VIEW_TASK(ConsoleRole.VIEWER, false),
    /** Took audit entries away as a file. */
    EXPORT_AUDIT(ConsoleRole.VIEWER, false),

    DECIDE_TASK(ConsoleRole.APPROVER, false),
    ACCEPT_TASK(ConsoleRole.APPROVER, false),
    DECLINE_TASK(ConsoleRole.APPROVER, true),
    DELEGATE_TASK(ConsoleRole.APPROVER, false),

    PAUSE_AGENT(ConsoleRole.OPERATOR, false),
    RESUME_AGENT(ConsoleRole.OPERATOR, false),
    PAUSE_ALL_AGENTS(ConsoleRole.OPERATOR, true),
    RESUME_ALL_AGENTS(ConsoleRole.OPERATOR, false),
    ROLLBACK_AGENT(ConsoleRole.OPERATOR, true),
    PAUSE_SESSION(ConsoleRole.OPERATOR, false),
    RESUME_SESSION(ConsoleRole.OPERATOR, false),
    CANCEL_TURN(ConsoleRole.OPERATOR, true),
    CANCEL_WORKFLOW(ConsoleRole.OPERATOR, true),
    RETRY_STEP(ConsoleRole.OPERATOR, true),
    SKIP_STEP(ConsoleRole.OPERATOR, true),
    REASSIGN_TASK(ConsoleRole.OPERATOR, true),
    PAUSE_TRIGGER(ConsoleRole.OPERATOR, false),
    RESUME_TRIGGER(ConsoleRole.OPERATOR, false),
    RUN_TRIGGER(ConsoleRole.OPERATOR, false),
    PAUSE_ROBOT(ConsoleRole.OPERATOR, false),
    RESUME_ROBOT(ConsoleRole.OPERATOR, false),

    CHANGE_POLICY(ConsoleRole.POLICY_ADMIN, true),
    REVERT_POLICY(ConsoleRole.POLICY_ADMIN, true),
    /** Approve or reject a policy change someone else proposed. */
    REVIEW_POLICY(ConsoleRole.POLICY_ADMIN, false),
    PUBLISH_WORKFLOW(ConsoleRole.POLICY_ADMIN, true),

    ERASE_SUBJECT(ConsoleRole.ADMIN, true);

    /** The actions that only stop something, which a person may need most when other things are failing. */
    private static final java.util.Set<ControlAction> STOPS = java.util.EnumSet.of(PAUSE_AGENT, PAUSE_ALL_AGENTS,
            PAUSE_SESSION, CANCEL_TURN, CANCEL_WORKFLOW, PAUSE_TRIGGER, PAUSE_ROBOT);

    private final ConsoleRole role;
    private final boolean needsReason;

    ControlAction(ConsoleRole role, boolean needsReason) {
        this.role = role;
        this.needsReason = needsReason;
    }

    public ConsoleRole role() {
        return role;
    }

    public boolean needsReason() {
        return needsReason;
    }

    /** True for pausing and cancelling, which {@link Governance} does even when the audit log cannot be written. */
    public boolean stops() {
        return STOPS.contains(this);
    }
}
