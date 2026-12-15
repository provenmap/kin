# Durable Agents for Apache Pekko

A Java 21 library that runs LLM agents and workflows as event-sourced, sharded Pekko entities. The functional spec is [docs/Durable Agents for Apache Pekko functional spec.md](docs/Durable%20Agents%20for%20Apache%20Pekko%20functional%20spec.md). This repository holds the library and a runnable example. The commerce kit and the edge node are not part of it.

Package `io.durableagents`, artifacts `durable-agents-*`.

## Run the example

You need Java 21. On macOS:

```sh
brew install openjdk@21
```

`run-example.sh` finds Homebrew's openjdk@21 by itself. For other tools, set
`JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home`.

```sh
./run-example.sh               # one node
./run-example.sh --cluster 3   # three JVMs in one cluster, with "Stop node" in the viewer
./run-example.sh --help
```

The first run downloads dependencies and builds the modules. Postgres runs on a free port in a temporary directory and is removed on exit. It does not touch a Postgres you already run. Stop the example with Ctrl+C.

Then open http://127.0.0.1:8090/.

The example is a returns desk. A classifier agent reads each return request and decides for itself what to check first: the order, the carrier's tracking record, the customer's recent returns, or replacement stock (over MCP). A low-value claim gets no checks; a high-value damage claim gets two at once. A workflow routes it to an automatic refund, a human review or a decline, calls a warehouse tool over MCP, waits for a carrier (an external task) and a parcel-received event, and settles after a timer. A returns-assistant agent answers customer chats in parallel. Built-in traffic starts a request every 6 seconds, and a built-in reviewer answers the human tasks.

### What to look at in the viewer

| Tab | Try this |
| --- | --- |
| Workflows | Pick an instance. The graph colours each node as it runs: blue running, amber waiting, green finished. The step list below shows attempts and results. Click the **Classify** step to see the path the agent took inside it: which tools it chose at each model call, retries, and its answer. The workflow is fixed; the agent's path is not, and it differs between instances. |
| Cluster | With `--cluster 3`, press **Stop node** on a worker. The JVM halts at once. After about 10 seconds the cluster removes it, and its workflow instances and sessions show up on the other nodes and carry on from their last finished step. |
| Sessions | One agent session's path as a graph (each model call, the tools it chose, approvals, the outcome), then tokens and cost per call, then its events in order. Chats that ask for a refund above 50 show the approval between the model's choice and the refund. The text itself is not shown: it stays in the payload store. |
| Replay | Pick a finished workflow, choose model `demo-v2` and run a step replay or a run replay. `demo-v2` refunds changed-mind returns up to 60 instead of 30, so replays of those requests show where the new model turns off. |

The activity strip at the bottom shows every event as it is persisted: ids, names, counts and costs only.

### Options

| Option | Effect |
| --- | --- |
| `--cluster N` | Run N nodes: this JVM and N-1 worker JVMs. Turns on demo mode. |
| `--rate SECONDS` | Start a return request this often (default 6) |
| `--no-traffic` | Start nothing |
| `--no-auto-review` | Leave human tasks open |
| `--demo` | Demo mode without `--cluster`. **Stop node** appears only on other nodes, never on the viewer's own. |
| `--viewer-port`, `--mcp-port` | Defaults 8090 and 8091 |

### A real model

Without settings, the example uses a built-in scripted model named `demo`, so it runs offline and costs nothing. To use a real model through LangChain4j:

```sh
DURABLE_AGENTS_MODEL=ollama:llama3.2 ./run-example.sh                      # OLLAMA_URL, default http://localhost:11434
DURABLE_AGENTS_MODEL=openai:gpt-4o-mini OPENAI_API_KEY=... ./run-example.sh
```

The key is read from the environment and is not logged. Small local models may not return valid JSON for the classifier every time; the agent retries with the schema error and then fails the step.

## Run the tests

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
./gradlew test
```

54 tests. The Postgres tests start their own embedded Postgres. Add `--rerun` to run them again when nothing has changed.

| Module | Tests | Covers |
| --- | --- | --- |
| core: AgentSessionTest | 21 | Tools, approvals (ask above a limit, reject, propose only), output schema retry, budgets per call, session and day, durability rules 2 and 3 after a crash, pause, resume, rollback, fallback model, streaming, summarising history, guardrails, repeated turn ids, erasure |
| core: WorkflowTest | 14 | Every node type, retries then onError, parallel and join, compensation, a non-idempotent tool sent to a person after a crash, version pinning, validation, cancel |
| core: ReplayTest | 6 | Step replay with the same and a different model, run replay divergence, replay writes nothing, expressions |
| postgres | 2 | Full restart on a new actor system recovers a waiting workflow and its human task; payload write, read and erase |
| langchain4j | 5 | The gateway against fake LangChain4j models |
| mcp | 4 | MCP endpoint over HTTP with scopes, 401 without a token, MCP tools used by an agent, MCP over stdio with a child process |
| grpc | 1 | gRPC tool service in process |
| viewer | 1 | Every viewer endpoint and the event stream |

## Modules

| Module | Directory | What it holds |
| --- | --- | --- |
| `durable-agents-core` | durable-agents/core | Agents, tools, approvals, budgets, controls, task inbox, workflow engine, replay, payload store interface, activity feed, OpenTelemetry spans and metrics |
| `durable-agents-postgres` | durable-agents/postgres | Journal, snapshot and payload tables for pekko-persistence-r2dbc; Postgres payload store; `DevPostgres` (embedded Postgres for development) |
| `durable-agents-langchain4j` | durable-agents/langchain4j | Model gateway over LangChain4j chat models, streaming and blocking |
| `durable-agents-mcp` | durable-agents/mcp | MCP client (HTTP and stdio) whose tools register as agent tools; MCP endpoint on Pekko HTTP that publishes a tool registry |
| `durable-agents-grpc` | durable-agents/grpc | The gRPC tool contract (`durableagents/tool/v1/tool_service.proto`), a client tool source and a server |
| `durable-agents-viewer` | durable-agents/viewer | The read-only dev viewer: SVG and server-sent events on Pekko HTTP |
| `durable-agents-example` | durable-agents/example | The returns desk above |

### Using the library

```java
DurableAgents runtime = DurableAgents.builder(system)
        .modelGateway(LangChain4jModelGateway.builder().resolver(Models.byPrefix(ollamaUrl, openAiKey)).build())
        .payloadStore(PostgresPayloadStore.forSystem(system))
        .tools(new ToolRegistry().registerAnnotated(new MyTools()))   // methods marked @AgentTool
        .agent(AgentDefinition.builder("assistant", "1")
                .prompt("assistant", "1", "You are ...")
                .model("ollama:llama3.2")
                .tool("issue_refund", ApprovalRule.above("args.amount > limits.refundLimit", "finance"))
                .build())
        .start();

runtime.agents().ask("assistant", "session-1", "Where is my order?");
runtime.workflows().publish(specJson, "me");
runtime.workflows().start("return-request", "instance-1", input, StartOptions.defaults());
runtime.tasks().pending("finance");
```

[Main.java](durable-agents/example/src/main/java/io/durableagents/example/Main.java) shows a full setup, including cluster configuration. The workflow spec is [return-request.json](durable-agents/example/src/main/resources/io/durableagents/example/return-request.json).

## Where this differs from the spec

| Spec says | Built | Why |
| --- | --- | --- |
| gRPC tools via Pekko gRPC | grpc-java, generated by the protobuf Gradle plugin | The proto contract is what tool authors depend on, and it does not change if the client moves to Pekko gRPC later |
| Parallel/join and compensation in 1.1 | Built and tested now | The example workflow uses both |
| Expression language: open question | JSONata (`ExpressionEngine` is an interface) | It works on JSON state documents as they are |
| Minimum Pekko version: open question | Pekko 1.7, pekko-persistence-r2dbc 1.2, Pekko HTTP 1.4 | The r2dbc plugin for Pekko 2 was still a milestone release |
| Payload store: plain or encrypted rows (open) | Plain rows, deleted on erasure | Simplest option that meets rule 7 |
| Expressions checked against declared schemas | Syntax is checked, and every `state.x` an expression reads must be declared by the input schema or a node's output | Field types inside the schemas are not checked |
| An agent stops when its budget runs out; a session reserves its spend from the daily budget before each model call | Per-call budgets are enforced: the request's maximum reply tokens are lowered to fit. Session and daily budgets count only the input before a call, because the reply's size is not known yet. The last call that starts within a session or daily budget can take the total over it, and several sessions near the daily limit can each do so. The next call is then refused. | Reserving the largest possible reply refused even the first call. Not yet fixed: budgets are soft limits, not hard caps. |
| Version 1 done when: killing a node mid-workflow passes a test | A full-restart test in the Postgres module, plus the manual Stop node demo | There is no automated multi-JVM kill test yet |

The example also sets two cluster options for a small demo cluster: split brain resolver `keep-majority` with `stable-after = 5s`, and the sharding coordinator's `write-majority-plus` and `read-majority-plus` set to 0. While a stopped node is unreachable (about 10 seconds), the coordinator logs warnings that it cannot update its state. They stop once the node is removed.

## Not built

- Long-term memory (Postgres with pgvector). Version 1.1 in the spec. Session history and summarising are built.
- Publishing to Maven Central; the release plan's later steps.
- The commerce kit criteria for version 1 (the kit's milestone 1 running on the library). The kit is not in this repository.
