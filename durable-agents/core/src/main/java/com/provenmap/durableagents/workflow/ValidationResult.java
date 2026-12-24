package com.provenmap.durableagents.workflow;

import java.util.List;

/** Errors stop a spec from being published; warnings do not. Each message names the node it is about. */
public record ValidationResult(List<String> errors, List<String> warnings) {
    public boolean valid() {
        return errors.isEmpty();
    }

    @Override
    public String toString() {
        return (valid() ? "valid" : "invalid: " + String.join("; ", errors))
                + (warnings.isEmpty() ? "" : " (warnings: " + String.join("; ", warnings) + ")");
    }
}
