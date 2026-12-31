---
title: Agents and sessions
description: "What an agent, a session and a turn are, and what each turn records."
---

An agent is one LLM task with a fixed purpose. A session is one conversation with it.

## Agent

An `AgentDefinition` says what the agent is: its system prompt, model, tools, output type, budget and memory. It is code, and it has a version. Each turn records the agent version, prompt version and model it ran with.

An office role such as "customer service" is usually several agents joined by a [workflow](workflows.md), not one agent with a long prompt.

Agents act only through tools. Tools should call your domain's own commands, so that the rules that bind people also bind agents.

## Session

A session is identified by the agent type and an id you choose, such as a customer or ticket id. It holds the history that is sent to the model. It leaves memory after two idle minutes by default and is rebuilt from its events when it is next asked.

## Turn

One `ask` is one turn: from your input to the agent's final answer, with any number of model and tool calls between.

- **A repeated turn id does not run again.** Pass your own with `AskOptions.turnId(...)` to make a request safe to repeat. A session remembers its last 50 turns.
- **A turn outlives its caller.** `AskOptions.timeout(...)` limits how long your future waits. The turn carries on.
- **A turn ends in one of three ways.** `TurnResult.status()` is `COMPLETED`, `FAILED` or `CANCELLED`. Failures carry a [failure kind](../reference/failure-kinds.md).
- **A turn has a ceiling.** It fails with `STEP_LIMIT` after 12 model calls unless you change `maxModelCallsPerTurn`.

## Output

Without an output type, the answer is text: read `TurnResult.text()`. With `outputType(SomeRecord.class)` or `outputSchema(json)`, the answer is JSON that matches a schema: read `TurnResult.output()`. An answer that does not match goes back to the model with the error, twice by default, and then the turn fails with `INVALID_OUTPUT`.

## Versions

Register a new version beside the old one. New turns use the latest version unless an operator has chosen another:

- `agents().rollback(type, version, by)` moves new turns to a registered version.
- With [governance](../operate/governance.mdx), a rollout sends a share of sessions to a version.

`agents().pause(type, by)` holds every session of an agent before its next model call, until `resume`.
