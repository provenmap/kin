---
title: Configuration
description: "The settings in reference.conf, and the options of the runtime's builder."
---

## Settings

Set these in your `application.conf`. The defaults come from the library's `reference.conf`:

```properties file="../../durable-agents/core/src/main/resources/reference.conf"
```

`query-plugin-id` must match your journal. `PostgresConfig` and `Postgres.at(...)` set it.

With the simple start, `DurableAgents.on(storage)`, an `application.conf` is optional. From strongest to weakest, a setting comes from: the storage and the cluster provider, `.setting(path, value)` on the builder, system properties, your `application.conf`, the library's defaults for a simple start, and each library's `reference.conf`.

A Spring Boot application has [properties of its own](../get-started/spring-boot.md#settings).

## The runtime's builder

`DurableAgents.on(storage)` and `DurableAgents.builder(system)` must have a model gateway. Everything else is optional. `start()` builds and starts the runtime; `build()` returns it without starting it, and `runtime.start()` starts it later.

| Method | Default | Sets |
| --- | --- | --- |
| `modelGateway` | Required | How to reach [models](../guides/model-providers.mdx) |
| `agent`, `prompt` | None | Agent versions, and extra prompt versions for replay |
| `tools` | Empty | The tool registry |
| `skill`, `profile` | None | [Skills and profiles](../guides/skills-profiles-hooks.mdx) |
| `payloadStore` | The storage's with `on(storage)`; in memory with `builder(system)` | Where text is kept. **With `builder(system)`, set it for anything but tests** |
| `prices` | Free | Prices per model |
| `approvalPolicy` | The declared rules | Limits and rules read at call time |
| `people`, `assignmentPolicy` | Nobody, `AS_DECLARED` | [People](../guides/people-and-tasks.mdx) and who may take tasks |
| `trigger`, `eventSource` | None | [Triggers and events](../guides/triggers-and-events.mdx) |
| `externalTasks` | None | Handlers for outside systems |
| `fleet` | None | [Robots](../guides/robots.mdx) |
| `extension` | None | Add-on modules |
| `listener`, `openTelemetry` | None, global | [Observability](../operate/observability.md) |
| `role` | Every node | The cluster role that hosts sessions and workflows |
| `singleNode` | Off | `builder(system)` only: forms a cluster of one. It has no guard against a second instance |
| `setting` | None | `on(storage)` only: a Pekko or library setting |
| `waitForOtherInstance` | 60 seconds | `on(storage)` only: how long `start()` waits for another instance to stop |
| `cluster` | Off | `on(storage)` only: [several instances](../operate/clustering.md), found through the database |
| `expressionEngine` | JSONata | The expression language |
| `clock` | UTC system clock | Time, for tests |

## An agent's defaults

| Setting | Default |
| --- | --- |
| `maxModelCallsPerTurn` | 12 |
| `outputRetries` | 2 |
| `modelTimeout` | 120 seconds |
| `toolTimeout` | 30 seconds |
| `modelRetries`, `toolRetries` | 3 attempts, from 500 ms up to 10 seconds apart |
| `budget` | Unlimited |
| `memory` | Keep and send everything |
| `AskOptions.timeout` | 5 minutes |
