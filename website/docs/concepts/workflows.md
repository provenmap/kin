---
title: Workflows
description: "How a workflow, a versioned JSON graph, runs its steps, waits, retries, undoes work and resumes after a crash."
---

A workflow is a versioned JSON graph. The engine records each step's start and finish, so an instance resumes at its last finished step after a crash.

## When to use one

| Use | When |
| --- | --- |
| Agent with tools | A few quick calls inside one answer |
| Workflow | The route is known and must be the same every time, or the work waits for people, timers or outside systems |
| [Plan node](../guides/plan-nodes.md) | The route depends on the case, and the steps still have to wait, retry or be undone |

## State and expressions

Each instance has a JSON state document. A node's result is written to `state` under its id, or at the path in `output`. Expressions are [JSONata](https://jsonata.org/) and can read:

| Name | Holds |
| --- | --- |
| `input` | What the instance was started with |
| `state` | The results so far |
| `instance` | `instance.id` and `instance.workflowId` |

Publishing fails if an expression reads a `state` field that no node or schema declares.

## Retries and errors

A step runs once unless it has `retry`. The wait starts at one second, doubles each time, and stops growing at one minute; `backoff` and `maxBackoff` change that.

Only failures worth repeating are retried: a model failure, a transient tool failure, a failed or timed-out external task. A tool that refuses a call on a business rule is not asked again. When a step has finally failed:

1. If the node has `onError`, the instance goes there.
2. Otherwise the instance fails, and its undo steps run.

## Undo steps

`compensate` names the node that undoes a step. When the instance fails later, the undo nodes of the steps that finished run, most recent first, and the status is `COMPENSATING` meanwhile.

```json
{"id": "refund", "type": "tool", "tool": "issue_refund", "compensate": "undo_refund", "next": "pickup"},
{"id": "undo_refund", "type": "tool", "tool": "reverse_refund",
 "input": "{'refundId': state.refund.refundId}"}
```

## Versions

Publishing a workflow id again creates its next version. New instances use it. Running instances finish on the version they started with. You can publish from code, or [edit the workflow in the console](../operate/edit-workflows.mdx).

## Agent steps and their sessions

An `agent` node runs one turn. By default all steps of an instance that use the same agent share a session, so the agent remembers its earlier steps. Set `"session": "step"` to give a step a session of its own.

## Operating an instance

`workflows().status(id)` shows the open steps and `details(id)` adds the state. `cancel`, `retryStep` and `skipStep` each take who did it and why, and record both.

[Graph spec](../reference/graph-spec.md) lists every node type and its fields.
