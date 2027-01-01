---
title: How it works
description: "How sessions and workflow instances become Pekko entities, spread over a cluster and rebuilt from their recorded events."
---

Kin adds behaviour to Pekko modules you may already use. Sessions and workflow instances are entities: small, single-threaded units that Pekko spreads over the cluster and rebuilds from their recorded events.

```mermaid
flowchart TB
  app[Your application] --> rt[Kin runtime]
  subgraph jvm[Your JVMs]
    app
    rt --> sessions[Agent sessions]
    rt --> flows[Workflow instances]
  end
  sessions --> models[Models, through a gateway]
  sessions --> tools[Tools: Java, MCP, gRPC]
  flows --> tools
  flows --> sessions
  sessions --> db[(Your database: journal and payloads)]
  flows --> db
```

{/*
  PLACEHOLDER: the public ProvenMap board of Kin's architecture.
  It shows nothing until this comment is removed. When the board is published:
  1. Replace BOARD-EMBED-URL with the board's public embed address.
  2. Remove the comment marks above and below.
  3. Run `npm run build`.

The same architecture as a ProvenMap board, built from this repository's source. Open a box to see what it is and what it depends on:

<iframe
  src="BOARD-EMBED-URL"
  title="Kin architecture on ProvenMap"
  style={{width: '100%', height: '640px', border: 0, borderRadius: '8px'}}
  loading="lazy"
  allowFullScreen
/>
*/}

## The pieces

| Piece | What it is | One entity per |
| --- | --- | --- |
| Agent session | One conversation with one agent: its history, open turn and pending approvals | Agent type and session id |
| Workflow instance | One run of a published graph: its state and open steps | Instance id |
| Daily budget | Tokens and spend used today | Agent type and day |
| Task inbox | Work waiting for a role or a person | Role or person |
| Directory | Who can take work, and what they can do | Kind: person, agent, robot |
| Journal | The recorded events, through Pekko Persistence | |
| Payload store | Prompts, replies, tool inputs and outputs, [kept apart from the events](personal-data.md) | |

You reach all of them through one `Kin` object:

| Call | For |
| --- | --- |
| `runtime.agents()` | Ask, cancel, pause, resume and roll back agents |
| `runtime.workflows()` | Publish specs; start, inspect, cancel and retry instances; publish events |
| `runtime.tasks()` | List and decide what waits for people |
| `runtime.directory()` | Find participants and set presence |
| `runtime.replay()` | Replay recorded sessions and workflows |
| `runtime.erase(subjectId)` | Delete a data subject's payloads |

## One turn, step by step

1. Your code calls `ask`. The session's entity starts on some node, or is already running there.
2. The entity records that a model call has started, then makes it.
3. The reply is recorded. If it asks for tools, each call is checked against its [approval rule](../guides/tools-and-approvals.mdx), its start is recorded, and it runs. Calls in one reply run at the same time unless the agent asks for `sequentialTools()`.
4. Results go back to the model, and the loop repeats until the model answers.
5. The answer is checked against the output schema and guardrails, recorded, and returned.

No thread is held while the entity waits for a model, a tool or a person.

## Where it runs

| Mode | Needs | How |
| --- | --- | --- |
| Single node | One JVM, one database | `Kin.on(storage)`, or `.singleNode()` on `builder(system)`; the node forms a cluster of one |
| Cluster | Pekko Cluster and a shared database | Your usual Pekko Cluster set-up. See [Clustering](../operate/clustering.md) |

Application code is the same in both. Agents, tools, skills and triggers are defined in code, so **every node must register the same ones**. Workflow specs are data: publish one from any node and all of them see it.
