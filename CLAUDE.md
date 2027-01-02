# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

Kin is a Java 21 library that runs LLM agents and workflows as event-sourced, sharded Apache Pekko entities. Every model call, tool call and workflow step is recorded in the application's Postgres before the next one starts. It runs inside the host application; there is no separate server. Version `0.1.0-SNAPSHOT`, group `com.provenmap.kin`, not on Maven Central.

## The three kinds of participant

Read this before any change. A **participant** is anything a workflow can give work to. There are three kinds, and the library treats them as one model:

| | AI agent | Robot | Person |
| --- | --- | --- | --- |
| What it is | One LLM task with a fixed purpose (`AgentDefinition`) | A machine reached through a `FleetConnector` | A human with an inbox, capabilities and presence |
| Typical time | Seconds | Minutes | Hours to days |
| Can be offline | No | Often | Yes |
| Can decline | No | When it cannot take the task | Yes; the task moves on and never comes back |
| In a replay | Asked again | Recorded result | Recorded result |
| Code | `agent/` | `robot/` | `participant/`, `inbox/` |

- **"Agent" on its own always means one LLM task**, never a robot or a person. Keep that wording in code, Javadoc and docs. Use "participant" for all three.
- All three take work the same way: a workflow `task` node asks for a **capability**, the runtime picks a participant, and it accepts, reports progress, then finishes or fails. The assignment policy, not the graph, decides whether a step goes to an agent or a person.
- A change to assignment, `task` nodes, presence or the directory must hold for all three kinds. `TaskNodeTest`, `DirectoryTest` and `RobotTest` cover them.
- The robot's entity is not the robot: nothing is recorded as done until the robot reports it, and position reports are never journaled.
- The person's entity offers tasks and records decisions; it never acts for the person. Events name people by id only (`person:asha`); names stay out of the journal.

Detail: `website/docs/concepts/participants.md`, and `docs/abstract-agents.md` for the design behind it.

## Commands

Gradle 9.9.4 needs Java 17 to 27 to run. The build compiles and tests with a Java 21 toolchain, which Gradle downloads if it finds none. If `java -version` works, leave `JAVA_HOME` unset. If it does not, set `JAVA_HOME` to an installed JDK; a path that does not exist stops `./gradlew` with an error. For Homebrew's `openjdk@21`:

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
```

| Task | Command |
| --- | --- |
| All tests | `./gradlew test` |
| One module | `./gradlew :kin-core:test` |
| One class | `./gradlew :kin-core:test --tests 'com.provenmap.kin.AgentSessionTest'` |
| One method | `./gradlew :kin-core:test --tests 'com.provenmap.kin.AgentSessionTest.<method>'` |
| Run again with nothing changed | add `--rerun` (the build cache is on) |
| See test stdout | add `-PshowTestOutput` |
| Code shown in the docs | `./gradlew :docs-snippets:test` |
| Javadoc for the site | `./gradlew apiDocs` (writes `website/static/api`) |
| Install to `~/.m2` | `./gradlew publishToMavenLocal` |
| Example app | `./run-example.sh --manual` or `./run-example.sh --cluster 3`, then http://127.0.0.1:8090/ |

There is no lint task. `-Xlint:unchecked` and `-Xlint:deprecation` are on for every compile.

Test classes run one at a time (`maxParallelForks = 1`) because the Postgres and cluster tests share the machine. The Postgres tests start their own embedded Postgres; no database or API key is needed for any test.

Docs site (`website/`, Docusaurus, Node 20+): `npm ci`, `npm start`, `npm run build`. Run `./gradlew apiDocs` before the first site build. `npm run build` is what CI runs and it fails on a broken link or a missing snippet region.

Console frontend (`kin/console/frontend`, TypeScript, Preact, Vite, Node 22.18+): `npm test`, `npm run build`. The build writes into `kin/console/src/main/resources/com/provenmap/kin/console/ui`, and **that built output is committed** so the Java build needs no Node. After a frontend change, run both and commit the result.

CI (`.github/workflows/docs.yml`) runs only `./gradlew :docs-snippets:test apiDocs` and the site build. It does not run the module tests; run `./gradlew test` locally.

## Layout

Gradle project names differ from directories: `:kin-<name>` is `kin/<name>`, and `:docs-snippets` is `website/snippets` (see `settings.gradle.kts`). Dependency versions are in `gradle/libs.versions.toml`.

Module dependencies:

- `kin-core`: everything else depends on it. Agents, tools, approvals, budgets, workflows, participants, triggers, robots, skills, replay.
- `kin-postgres`: journal, snapshots and payloads through Pekko Persistence R2DBC; `Postgres.at(...)`.
- `kin-governance`: policy, roles, audit. Plugs into core through `RuntimeExtension` (`.extension(...)` on the builder); core does not depend on it.
- `kin-console`: depends on governance. `kin-viewer`: depends on core, governance is `compileOnly`.
- `kin-console-mcp`: the console's views and controls as MCP tools (`ConsoleMcp`). Depends on console and mcp. It reads through `ConsoleOperations` (`Console.operations()`) and acts through `Governance`; its tools are never put in the runtime's `ToolRegistry`. A console route that gains a view or an action needs its tool added in `ConsoleMcpTools`, in a `ConsoleMcp.Group`.
- `kin-langchain4j`, `kin-mcp`, `kin-grpc`: model gateway and tool transports.
- `kin-robot-gateway`: the `RobotLink` gRPC contract robots connect with (`robot_link.proto`) and `RobotGateway`, a `FleetConnector` that serves it. Plan: `docs/robot-infrastructure-plan.md`.
- `kin-robot-testkit`: `TestRobot` (a scripted robot that speaks RobotLink), `InProcessGateway`, and `RobotDevServer`, the in-memory runtime the client libraries are tested against (`./gradlew :kin-robot-testkit:installDist`).
- `kin-vda5050`: `Vda5050Connector`, a `FleetConnector` for VDA 5050 AGVs over MQTT (`MqttLink`, `PahoMqttLink`), with `SimulatedAgv` and `InMemoryMqtt` for tests.

Outside Gradle, `clients/` holds the robot-side libraries generated from `robot_link.proto`: `clients/python` (`kin_robot`, with a ROS 2 adapter) and `clients/rust/kin-robot`. `clients/README.md` is the behaviour both follow and the scenario list both are tested with. A change to the proto or to that behaviour needs both clients and `TestRobot` updated.
- `kin-spring-boot-starter`: core + postgres, Spring Boot 4.2; langchain4j is `compileOnly`.
- `kin-example`, `kin-spring-boot-sample`, `docs-snippets`: applications, not published.

## Architecture

`Kin` (`kin/core/.../Kin.java`) is the single entry point. `Kin.on(storage)` creates and owns an actor system (simple start, `internal/SimpleStart.java`, `kin-simple-start.conf`); `Kin.builder(system)` uses the application's own. The journal format is the same either way. From it: `agents()`, `workflows()`, `tasks()`, `directory()`, `replay()`, `erase(subjectId)`.

Each public package has an `internal` subpackage holding the Pekko entities and their `*Command` / `*Event` / `*State` types:

- `agent/internal`: `AgentSessionEntity` (one per agent type and session id), `BudgetEntity` (per agent type and day), `AgentControlEntity`.
- `workflow/internal`: `WorkflowEntity` (one per instance), `SpecEntity`, `EventWaitEntity`.
- also `participant/internal`, `trigger/internal`, `robot/internal`.

`internal` packages are left out of the Javadoc and are not API. Anything that is journaled or crosses nodes implements `internal/JsonSerializable`, which `reference.conf` binds to Jackson JSON. Changing a recorded event's shape changes the journal format; `SerializationTest` checks that null fields stay null across nodes.

Agents, tools, skills and triggers are defined in code, so every node must register the same ones. Workflow specs are data (validated against `graph-spec.schema.json`) and are published at run time.

The durability rules in `website/docs/concepts/durability.md` are the contract the entities implement; read them before changing an entity. In short: record a result before the next step; never ask again on recovery; record the start of an outside call and then its finish; a call with a start and no finish is repeated only if the tool is `readOnly` or `idempotent`, otherwise a person gets a task; every tool call carries a stable idempotency key; replay calls no real tool and writes no business event; personal data goes to the payload store, never into events.

Defaults for every `kin.*` setting are in `kin/core/src/main/resources/reference.conf`.

## Tests

Core tests run on a single-node cluster with the in-memory journal from `TestSupport.config()` (Pekko `ActorTestKit` + `PersistenceTestKit`), with `ScriptedModelGateway` standing in for a model and `InMemoryPayloadStore` for payloads. Crash recovery is tested with `simulateCrash`, which needs `kin.allow-simulated-crash = on`. Assertions use AssertJ.

`docs/built-against-the-spec.md` lists each test class, what it covers, and where the library differs from the spec.

## Documentation

- `website/docs` is the user documentation. `docs/` holds design notes, plans and specs kept as a record; it is not user documentation.
- Java shown on a docs page is real code in `website/snippets`, compiled and mostly run as tests. A page references a file and region: ` ```java file="src/test/java/guides/AgentGuideTest.java#tools" `, marked in the source with `// docs:start:tools` and `// docs:end:tools`. When an API changes, update the snippets and run `./gradlew :docs-snippets:test`.
- Style (from `website/docs/contributing.md`): say what the library does in plain words with the real names of classes and settings; state a limit where the reader meets it and list it in `website/docs/reference/limits.md`; make an absolute claim only when a test shows it.
