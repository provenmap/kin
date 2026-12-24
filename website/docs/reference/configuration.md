---
title: Configuration
description: "The settings in reference.conf, and the options of the runtime's builder."
---

## Settings

Set these in your `application.conf`. The defaults come from the library's `reference.conf`:

```properties file="../../durable-agents/core/src/main/resources/reference.conf"
```

`query-plugin-id` must match your journal. `PostgresConfig` sets it.

## The runtime's builder

`DurableAgents.builder(system)` must have a model gateway. Everything else is optional.

| Method | Default | Sets |
| --- | --- | --- |
| `modelGateway` | Required | How to reach [models](../guides/model-providers.mdx) |
| `agent`, `prompt` | None | Agent versions, and extra prompt versions for replay |
| `tools` | Empty | The tool registry |
| `skill`, `profile` | None | [Skills and profiles](../guides/skills-profiles-hooks.mdx) |
| `payloadStore` | In memory | Where text is kept. **Set it for anything but tests** |
| `prices` | Free | Prices per model |
| `approvalPolicy` | The declared rules | Limits and rules read at call time |
| `people`, `assignmentPolicy` | Nobody, `AS_DECLARED` | [People](../guides/people-and-tasks.mdx) and who may take tasks |
| `trigger`, `eventSource` | None | [Triggers and events](../guides/triggers-and-events.mdx) |
| `externalTasks` | None | Handlers for outside systems |
| `fleet` | None | [Robots](../guides/robots.mdx) |
| `extension` | None | Add-on modules |
| `listener`, `openTelemetry` | None, global | [Observability](../operate/observability.md) |
| `role` | Every node | The cluster role that hosts sessions and workflows |
| `singleNode` | Off | Forms a cluster of one |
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
