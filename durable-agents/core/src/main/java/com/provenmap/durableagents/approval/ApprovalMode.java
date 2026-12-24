package com.provenmap.durableagents.approval;

/** What happens when the model calls a tool that changes state. Read-only tools never ask. */
public enum ApprovalMode {
    /** The tool does not run. The proposed call goes to a human, who performs the action themselves. */
    PROPOSE_ONLY,
    /** The session pauses until a human decides. */
    ALWAYS_ASK,
    /** A condition on the call's arguments decides whether the session pauses. */
    ASK_ABOVE_LIMIT,
    /** The tool runs at once. */
    NEVER_ASK
}
