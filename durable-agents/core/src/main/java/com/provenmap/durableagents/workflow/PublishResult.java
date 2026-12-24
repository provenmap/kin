package com.provenmap.durableagents.workflow;

/** The outcome of publishing a spec: the version it was given, or why it was refused. */
public record PublishResult(String workflowId, int version, ValidationResult validation) {
    public boolean published() {
        return validation.valid() && version > 0;
    }
}
