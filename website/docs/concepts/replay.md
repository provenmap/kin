---
title: Replay
description: "Run a recorded session or workflow with another model or prompt, and compare the results. No tool is called."
---

Replay takes a recorded session or workflow and asks what another model or prompt would have done. It reads the journal, calls the model, and writes a report. It never calls a tool.

| Mode | What it does | What it tells you |
| --- | --- | --- |
| Step replay | Sends each recorded model call to the new model on its own, and compares the answers | Does it decide the same at each point? |
| Run replay | Runs the whole turn again. A tool call with the same arguments gets its recorded result. At the first call that differs, it stops | Does it reach the same outcome, and if not, where does it turn off? |

A run replay of a workflow also checks whether the decision after an agent step would take a different path.

The [report](pathname:///api/com/provenmap/durableagents/replay/ReplayReport.html) lists each step with the recorded and new output, whether they match, and the token and cost difference.

## Replay is not an eval

Replay stops where the runs part, because it has no real system to act on. To score a new model over a whole run, start real runs against a test system with `Overrides`, which name a model, prompt version or agent version for that run only, and read the outcome with a `DurableAgentsListener`.

## What cannot be replayed

A session whose payloads were erased still shows its steps, models, tokens and costs. It has no text to replay.

See [Testing](../guides/testing.mdx#replay-recorded-work-in-ci) for replay in CI.
