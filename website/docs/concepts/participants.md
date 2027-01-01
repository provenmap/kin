---
title: Participants
description: "How a workflow step picks a person, an AI agent or a robot by what they can do."
---

A participant is anything a workflow can give work to: a person, an AI agent or a robot. A `task` node asks for a **capability**, such as `approve-refund`, and the runtime picks who takes it.

```json
{"id": "review", "type": "task", "title": "Approve a large refund",
 "assignTo": {"capability": "approve-refund", "kinds": ["person", "agent"],
              "when": "input.amount <= limits.maxAmount"},
 "input": "{'amount': input.amount}",
 "timeout": "PT4H", "escalateTo": "returns-lead", "next": "approved"}
```

## How someone is chosen

1. Find active participants with the capability, of the kinds the node allows.
2. Drop the kinds the **assignment policy** does not allow for this task.
3. Drop anyone who is busy, away or offline, has already declined it, or for whom `when` is false. `limits` are that participant's own limits. A person whose presence was never set can still be chosen.
4. Take the one with the fewest open tasks. Ties go to the first id.

If nobody qualifies, the task waits in a role inbox. The inbox is named by the node's `role`, or by the capability.

## Moving work between people and agents

The assignment policy is separate from the workflow. With `NO_AGENTS`, the node above always goes to a person. With `AS_DECLARED`, an agent that has the capability and a high enough limit can take it. The graph does not change.

## The three kinds differ

| | Agent | Robot | Person |
| --- | --- | --- | --- |
| Typical time | Seconds | Minutes | Hours to days |
| Can be offline | No | Often | Yes |
| Can decline | No | When it cannot take the task | Yes; the task moves on and never comes back |
| In a replay | Asked again | Recorded result | Recorded result |

## Presence

A participant is `AVAILABLE`, `BUSY`, `AWAY` or `OFFLINE`. Your application sets it for people, from a login or a calendar. Someone who goes away or offline hands back the workflow tasks offered to them. Presence is shared between nodes and is not recorded in the journal.

Events name people by id only, such as `person:asha`. Display names stay in your own directory.

Guides: [People and tasks](../guides/people-and-tasks.mdx) and [Robots](../guides/robots.mdx).

Treating the three as one kind is where the library's name comes from: [Why it is called Kin](why-kin.md).
