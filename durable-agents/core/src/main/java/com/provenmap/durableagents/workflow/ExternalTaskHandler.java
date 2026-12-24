package com.provenmap.durableagents.workflow;

import java.util.concurrent.CompletionStage;

/** Sends external tasks to one outside system. Register one per system name on every node. */
@FunctionalInterface
public interface ExternalTaskHandler {
    /** Hands the task over. The stage completes when the system has accepted it, not when the work is done. */
    CompletionStage<Void> dispatch(ExternalTask task);
}
