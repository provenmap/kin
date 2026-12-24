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
- **An automated test that kills a JVM in a cluster.** A full restart on Postgres is tested, and the example's **Stop node** shows the cluster case by hand.
- **Encryption of payloads.** Rows are stored as plain JSON.

## Workflows

- Events are not kept for a step that is not waiting yet.
- Publishing checks that the `state` fields an expression reads exist, but not their types.
- A plan node does not yet enforce that expressions read only the plan's input and earlier steps, or that a plan carries no free text.

## Participants

- When every robot with a capability is busy, the task goes to a role inbox. It does not wait for the next free robot.
- Presence is not recorded, and a person with no presence set can be given work.
- Counts of open tasks are approximate after a full cluster restart.
- Only people can be given a task by `reassign`. Retry the step to move work from an agent or robot.

## Budgets

- Budgets hold within the error of the input token estimate.
- A budgeted answer may be cut short when little is left.

## Interfaces that may change

- The gRPC tool contract is not frozen.
- `runtime.services()` and packages named `internal` are for the library's own modules.
