package com.provenmap.kin;

import com.provenmap.kin.agent.TurnResult;
import com.provenmap.kin.inbox.HumanTask;
import com.provenmap.kin.workflow.WorkflowResult;

/**
 * Callbacks from the library, run on the node where the entity lives, after the event is persisted.
 * They are the eval hook for reading outcomes, and the way an application feeds its own inbox or alerts.
 * They are called at most once per event; a callback missed during a crash is not repeated.
 * Implementations must not block.
 */
public interface KinListener {

    KinListener NONE = new KinListener() {};

    default void onTurnFinished(TurnResult result) {}

    default void onWorkflowFinished(WorkflowResult result) {}

    default void onTaskOpened(HumanTask task) {}

    default void onControlEvent(ControlEvent event) {}
}
