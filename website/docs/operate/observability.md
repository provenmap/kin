---
title: Observability
description: "The OpenTelemetry traces and metrics the library emits, and the callbacks your own code can listen to."
---

The library emits OpenTelemetry traces and metrics. It uses the global OpenTelemetry instance, or one you pass to `.openTelemetry(...)` on the builder. Until your application installs an SDK, nothing is exported.

## Spans

| Span | Attributes |
| --- | --- |
| `model_call <agent>` | `durable_agents.agent`, `durable_agents.session`, `gen_ai.request.model`, `gen_ai.usage.input_tokens`, `gen_ai.usage.output_tokens` |
| `tool_call <tool>` | `durable_agents.agent`, `durable_agents.tool` |
| `workflow_step <node>` | `durable_agents.workflow`, `durable_agents.workflow.instance`, `durable_agents.workflow.node`, `durable_agents.outcome` |

Session and instance ids appear in spans, so keep [personal data out of ids](../concepts/personal-data.md).

## Metrics

| Metric | Type | Unit |
| --- | --- | --- |
| `durable_agents.model.tokens` | Counter | tokens |
| `durable_agents.model.cost` | Counter | your price table's currency |
| `durable_agents.model.duration` | Histogram | ms |
| `durable_agents.tool.duration` | Histogram | ms |
| `durable_agents.workflow.step.duration` | Histogram | ms |

## Callbacks

`DurableAgentsListener` is called on the node where the work happened, after it is recorded:

| Method | Called when |
| --- | --- |
| `onTurnFinished` | A turn ends |
| `onWorkflowFinished` | An instance ends |
| `onTaskOpened` | Something waits for a person |
| `onControlEvent` | A budget ran out, or an agent was paused |

Each is called at most once, and a call missed in a crash is not repeated. It must not block.

## Live activity

`runtime.activity().subscribe(actorRef)` receives a short notice for each event in the cluster. Delivery is best effort. The dev viewer uses it.
