---
title: Run the example
description: "Run a returns desk with agents, a workflow, people and robots on your machine. It works offline and needs no API key."
---

The example is a returns desk. An agent reads each return request and decides what to check. A workflow then refunds it, asks a person, plans a replacement or declines. It runs offline with a built-in scripted model, so it needs no API key.

## Start it

You need Java 21. On macOS, `brew install openjdk@21`; the script finds it by itself.

From the root of the repository:

```bash
./run-example.sh --manual
```

The first run downloads dependencies and builds the modules. The example starts its own Postgres in a temporary directory and removes it on exit. Stop everything with Ctrl+C.

Open the dev viewer at http://127.0.0.1:8090/.

## Follow one request

With `--manual`, nothing moves until you press a button above the map. Press **Broken item, large amount**.

![The work map: the return-request workflow asked the returns-classifier agent, which used two tools, and the work now waits for a person named ben](/img/viewer-work-map.png)

The numbers on the lines are the order things happened in. The classifier agent called two tools at once, the workflow found that the refund is over 50, and it picked a person whose limit covers the amount. The work stops there until you press **Approve** or **Reject**.

| Button | What it shows |
| --- | --- |
| Broken item, small amount | One agent decides and the workflow does the rest: refund, label, courier, robot |
| Broken item, large amount | Two checks at once, then a person has to approve |
| Wrong item sent | A second agent [writes the steps](../guides/plan-nodes.md) the workflow then runs |
| Changed their mind | The agent checks past returns and the workflow declines |
| Chat: where is my order? | An agent [asks another agent](../guides/agents-calling-agents.mdx) |
| Chat: please refund me | A refund above 50 stops for [approval](../guides/tools-and-approvals.mdx) |

Tick **one step at a time** to move the map on with **Next**. Only the map waits; the system carries on.

## Stop a node

```bash
./run-example.sh --cluster 3
```

This starts three JVMs in one cluster, with traffic of its own. On the **Floor** tab, press **Stop node** on a worker. That JVM halts at once, without a clean shutdown. Its sessions and workflows start on the other nodes and carry on from their last finished step, and a panel counts what moved and which model calls were in flight and made again.

## Use a real model

```bash
DURABLE_AGENTS_MODEL=ollama:llama3.2 ./run-example.sh
DURABLE_AGENTS_MODEL=openai:gpt-4o-mini OPENAI_API_KEY=... ./run-example.sh
```

Ollama is expected at `http://localhost:11434`; set `OLLAMA_URL` to change it. A small local model may not return valid JSON for the classifier every time. The agent then asks again with the schema error, and after its retries the step fails.

## Options

| Option | Effect |
| --- | --- |
| `--manual` | Start nothing, pause the stock check, leave approvals open |
| `--cluster N` | Run N nodes: this JVM and N-1 worker JVMs. Turns on demo mode |
| `--rate SECONDS` | Start a return request this often (default 6) |
| `--no-traffic` | Start nothing |
| `--no-auto-review` | Leave people's tasks open instead of having the example answer them |
| `--autonomy` | Let the `refund-approver` agent take reviews up to 70 |
| `--demo` | Demo mode on one node |
| `--viewer-port`, `--mcp-port`, `--console-port` | Defaults 8090, 8091 and 8092 |

The [governance console](../operate/console.mdx) also runs, at http://127.0.0.1:8092/. Sign in as `ana`, `pia`, `olu`, `finn` or `vic`, all with the password `dev`.

The source is in `durable-agents/example`. `Main.java` shows a full setup, including cluster configuration.
