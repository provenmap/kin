---
title: Graph spec
description: "Every field and node type of a workflow's JSON, and the checks made when it is published."
---

A workflow is a JSON document. Its schema is `com/provenmap/kin/graph-spec.schema.json` in the core jar, so an editor or generator can use it. `workflows().validate(spec)` runs every check without publishing. To change a published workflow without writing JSON, [edit it in the console](../operate/edit-workflows.mdx).

## Document

| Field | Required | Meaning |
| --- | --- | --- |
| `schemaVersion` | Yes | `"1"` |
| `id` | Yes | The workflow's id: letters, digits, `.`, `_`, `-` |
| `start` | Yes | The first node's id |
| `nodes` | Yes | The nodes |
| `name`, `description` | | Shown on screens |
| `inputSchema` | | JSON Schema. A start whose input does not match is refused |
| `stateSchema` | | JSON Schema of the state |
| `ui` | | Free-form data for editors. The engine ignores it |

The version is assigned on publish.

## Fields any step can have

| Field | Meaning |
| --- | --- |
| `id`, `type` | Required |
| `name` | Shown on screens |
| `next` | The node that follows. Required, except on `decision`, `end`, `fail` and undo nodes |
| `input` | Expression for the step's input |
| `output` | Where in `state` to write the result. Default: the node's id |
| `timeout` | ISO-8601 duration, such as `PT30S` or `P1D` |
| `retry` | `{"maxAttempts": 3, "backoff": "PT1S", "maxBackoff": "PT1M"}` |
| `onError` | Where to go when the step has finally failed |
| `compensate` | The node that undoes this step |

## Node types

| Type | Does | Its own fields |
| --- | --- | --- |
| `agent` | Runs one agent turn | `agent`, `session` (`instance` or `step`) |
| `tool` | Calls a tool | `tool` |
| `decision` | Takes the first branch whose `when` is true | `branches` of `{when, next}`, `otherwise` |
| `human` | Waits for someone in a role | `role`, `title`, `escalateTo` (a role) |
| `task` | Gives work to a [participant](../concepts/participants.md) | `assignTo` of `{capability, kinds, when, waitForFree}`, `role`, `title`, `escalateTo` (a capability) |
| `external` | Sends work to an [outside system](../guides/triggers-and-events.mdx#hand-work-to-an-outside-system) and waits | `system` |
| `timer` | Waits | `duration`, or `until` (an expression giving a timestamp) |
| `event` | Waits for an [event](../guides/triggers-and-events.mdx) | `event`, `correlation` (an expression giving the key) |
| `subflow` | Runs another workflow and returns its result | `workflow` |
| `parallel` | Runs at least two branches side by side | `paths`, `join` |
| `join` | Waits for the branches | |
| `plan` | Runs steps [an agent writes](../guides/plan-nodes.md) | `agent`, `goal`, `allow`, `limits`, `approvePlan`, `replan` |
| `end` | Completes the instance | `result` (an expression) |
| `fail` | Fails the instance | `reason` |

`assignTo.kinds` defaults to `["person"]`. With `assignTo.waitForFree` true, a task that no one can take now waits and is offered again every `kin.task-wait-interval` until the node's `timeout`; without it the task opens in the `role` inbox.

## What a person's answer looks like in state

After a `human` or `task` node, `state.<node>.decision` is the kind of decision, such as `APPROVE`, `REJECT` or `COMPLETE`, and `state.<node>.by` is who made it.

## Checks on publish

The spec is refused if a node is missing or duplicated, an agent, tool or external system is not registered, an expression does not parse or reads an undeclared `state` field, a duration is not valid, or no `end` node can be reached. Unreachable nodes and unpublished subflows are warnings.
