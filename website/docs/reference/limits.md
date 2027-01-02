---
title: Limits
description: "What the library does not do today, and where it may not behave as you expect."
---

What the library does not do today, and where it behaves in a way you might not expect.

## Status

- **Unreleased.** The version is `0.1.0-SNAPSHOT`, and the API and stored event format may change.
- **Not on Maven Central.** [Build from source](../get-started/add-to-your-project.md).

## Not built

- **Long-term memory.** Sessions remember their own history. There is no memory or search across sessions.
- **Encryption of payloads.** Rows are stored as plain JSON.

## Workflows

- Events are not kept for a step that is not waiting yet.
- Publishing checks that the `state` fields an expression reads exist, but not their types.
- A plan node does not yet enforce that expressions read only the plan's input and earlier steps, or that a plan carries no free text.

## Governance and audit

- The list of approvals shows arguments too, and reading it is not recorded. Opening one approval is.
- Reading the audit log on the page or with `search_audit` is not recorded. Exporting it is.
- With `OidcAuth`, roles are fixed for the session unless the application sets `currentRoles`.
- An audit entry larger than Pekko's message limit between nodes (256 KiB by default, after compression) cannot be written from another node. A policy change holds the whole policy twice.
- A pause or cancel made while the audit log is down is missing from it when the log stays down for more than about a minute or the node stops. The application's own log still says who did it.
- The default audit log is in the same journal as everything else. When the whole journal is down, pausing an agent fails too, because the pause itself cannot be recorded.
- A reason or note a person types goes into the audit log as it is, and erasing a data subject does not remove it.

## Console over MCP

- With payloads off, `list_participants` and `search` still return people's display names.
- The `via` field of an audit entry is in the console's JSON and in `search_audit`. The audit page and the CSV export do not show it.
- There is no tool for deciding several approvals in one call, and none for the CSV export.
- Only the HTTP endpoint is covered by a test; `serverFor` with `McpStdioServer` is not.

## Participants

- When every robot with a capability is busy, the task goes to a role inbox unless the node sets `assignTo.waitForFree`. A waiting task asks again every `kin.task-wait-interval`; it is not told when a robot becomes free.
- A robot that was chosen and then turned the task down (busy, paused or unable to take it) is not offered that task again, also with `waitForFree`.
- A robot holds one task at a time.
- The robot client libraries are for Python and Rust. Neither is on a package index; install them from the repository's `clients` directory.
- TLS in the robot client libraries is not covered by a test.
- The ROS 2 adapter in the Python client is tested with stand-ins for `rclpy`. It has not been run against ROS 2 or Nav2.
- Retiring a robot does not end its open gateway stream. The robot is refused at its next connect.
- A pause does not stop the step's `timeout`. A paused robot's task fails with `TIMEOUT` if the pause outlasts it.
- A robot's entity keeps the last 20 milestones of a task. A connector that gives a milestone no update id has a milestone equal to the one before it taken as a repeat.
- `kin-vda5050` speaks VDA 5050 version 2 and lists its AGVs in code. It sends one order per task with `orderUpdateId` 0: no order updates, no horizon, no `factsheet` or `visualization` topics.
- With `kin-vda5050`, an order counts as sent when the AGV's state shows its `orderId`. `headerId` starts again from 1 when the application restarts.
- The silence check runs inside the robot's entity. If the node that ran the entity stops, the robot is shown as it was until the entity next receives a message.
- Presence is not recorded, and a person with no presence set can be given work.
- Counts of open tasks are approximate after a full cluster restart.
- Only people can be given a task by `reassign`. Retry the step to move work from an agent or robot.

## Budgets

- Budgets hold within the error of the input token estimate.
- A budgeted answer may be cut short when little is left.

## Interfaces that may change

- The gRPC tool contract is not frozen.
- `runtime.services()` and packages named `internal` are for the library's own modules.
