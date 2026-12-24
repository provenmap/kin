package com.provenmap.durableagents;

import com.provenmap.durableagents.agent.TurnResult;
import com.provenmap.durableagents.inbox.HumanTask;
import com.provenmap.durableagents.workflow.WorkflowResult;

/**
 * Callbacks from the library, run on the node where the entity lives, after the event is persisted.
 * They are the eval hook for reading outcomes, and the way an application feeds its own inbox or alerts.
 * They are called at most once per event; a callback missed during a crash is not repeated.
 * Implementations must not block.
 */
public interface DurableAgentsListener {

    DurableAgentsListener NONE = new DurableAgentsListener() {};

    default void onTurnFinished(TurnResult result) {}

    default void onWorkflowFinished(WorkflowResult result) {}

    default void onTaskOpened(HumanTask task) {}

    default void onControlEvent(ControlEvent event) {}
}
