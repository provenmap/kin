---
title: Plan nodes
description: "Let an agent write the steps for one case, within the tools and limits you allow."
---

In a `plan` node, an agent writes the steps for this one case. The engine checks them, adds the safeguards, records the plan and runs it with the same durability as a graph you drew.

Use one when the route depends on the case and the steps have to wait, retry or be undone. If a few quick tool calls are enough, use an ordinary agent.

```json
{
  "id": "resolve", "type": "plan", "agent": "returns-planner",
  "goal": "The customer was sent the wrong item. Send a replacement if one is in stock; otherwise refund the order.",
  "input": "{'orderId': input.orderId, 'amount': input.amount}",
  "allow": {
    "tools": [
      {"tool": "reserve_replacement", "compensate": "release_replacement"},
      {"tool": "issue_refund", "approval": {"when": "args.amount > 80", "role": "finance"}},
      {"tool": "notify_customer"}
    ]
  },
  "limits": {"maxSteps": 6, "maxPlanAttempts": 2, "timeout": "PT3M"},
  "next": "prepare"
}
```

## What happens

1. The planner agent gets the goal, the input and what it may use. It answers with a small graph.
2. The engine checks the graph. A plan that breaks a rule goes back with the errors, up to `maxPlanAttempts` times (3 by default). Then the step fails with `PLAN_INVALID`.
3. The engine adds the approvals and undo steps from `allow.tools`. The planner cannot remove them.
4. The plan is recorded. After a crash the recorded plan is used, and the planner is not asked again.
5. The plan runs as a child instance. Its result becomes the node's output.

The planner is an ordinary agent and may use its own read-only tools to look things up while planning. It never calls the plan's tools itself.

## Limits on a plan

- Only the node types, tools, agents, systems, events and workflows named in `allow`.
- At most `maxSteps` nodes, 12 by default.
- No plan inside a plan.

## Options

| Field | Effect |
| --- | --- |
| `approvePlan` | `{"role": "returns-lead", "when": "input.amount > 200"}`: a person approves, edits or rejects the plan first. An edited plan is checked again |
| `replan` | `{"maxTimes": 1}`: when a step fails for good, the failed plan's undo steps run and the planner writes a new plan for what is left |

Two intended rules are not enforced yet: that a plan's expressions read only its input and earlier steps, and that a plan carries no free text. See [Limits](../reference/limits.md).

In the example, press **Wrong item sent** to watch one being written and run.
