---
title: Failure kinds
description: "What each failure kind means for an agent's turn and for a workflow step."
---

## Turns

`TurnResult.failureKind()` when an agent's turn did not complete:

| Kind | Cause |
| --- | --- |
| `MODEL_FAILURE` | The model kept failing after retries and the fallback model |
| `TOOL_FAILURE` | A tool kept failing, or failed for good |
| `INVALID_OUTPUT` | The answer did not match the output schema after its retries |
| `GUARDRAIL` | A guardrail or output hook blocked the answer |
| `HOOK` | A hook refused the turn or a model call |
| `BUDGET` | A budget ran out |
| `STEP_LIMIT` | The turn reached `maxModelCallsPerTurn` |
| `BUSY` | The session could not take the turn |
| `ERASED` | The session's payloads were erased while the turn was open |
| `UNKNOWN_AGENT` | The agent version is not registered on the node |
| `CALL_REFUSED` | An agent call was refused, for example because it would form a loop |
| `HANDED_OFF` | The conversation went to another agent |
| `OPERATOR`, `CANCELLED` | A person stopped it |

## Workflow steps

`WorkflowResult.failureKind()` is the kind of the step that failed. "Retried" means the node's `retry` applies.

| Kind | Cause | Retried |
| --- | --- | --- |
| `AGENT_<kind>` | The agent's turn failed with a kind above | For model failure, busy and invalid output |
| `TOOL_REJECTED` | A business rule refused the call | No |
| `TOOL_FAILURE` | The tool failed | If the failure is transient |
| `TIMEOUT` | No result within `timeout` | For tools, external tasks and events |
| `OUTCOME_UNKNOWN` | A person marked an unknown call as failed | No |
| `EXTERNAL_FAILURE` | The outside system reported a failure | Yes |
| `DISPATCH_FAILED` | The handler could not hand the task over | Yes |
| `ROBOT_FAULT` | The robot reported a fault | Yes |
| `ROBOT_OFFLINE` | The task could not be sent to the robot within `robot-offline-queue-limit` | Yes |
| `ROBOT_UNAVAILABLE` | The robot was busy, could not take the task, or was retired while it held the task | Yes |
| `ROBOT_FAILED` | The robot reported a final failure | No |
| `SUBFLOW_<status>` | The child workflow did not complete | No |
| `PLANNER_<kind>` | The planner's turn failed | For model failure and busy |
| `PLAN_INVALID` | No acceptable plan after `maxPlanAttempts` | No |
| `PLAN_<status>` | The plan's own instance did not complete | No |
| `INPUT`, `EXPRESSION` | An expression could not be evaluated, or an event step's `correlation` gave no key | No |
| `ERASED` | The payloads it needed were erased | No |
| `FAIL_NODE` | The instance reached a `fail` node | |
| `NO_PATH` | Every branch ended without reaching an `end` node | |

A tool that is not idempotent and times out does not fail. It waits for a person to say what happened; see [Durability rules](../concepts/durability.md).
