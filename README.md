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
./run-example.sh --manual      # nothing moves until you start it; best for a first look
./run-example.sh               # one node, with traffic of its own
./run-example.sh --cluster 3   # three JVMs in one cluster, with "Stop node" in the viewer
./run-example.sh --help
```

The first run downloads dependencies and builds the modules. Postgres runs on a free port in a temporary directory and is removed on exit. It does not touch a Postgres you already run. Stop the example with Ctrl+C.

Then open http://127.0.0.1:8090/.

The example is a returns desk. A classifier agent reads each return request and decides for itself what to check first: the order, the carrier's tracking record, the customer's recent returns, or replacement stock (over MCP). A low-value claim gets no checks; a high-value damage claim gets two at once. A workflow routes it to an automatic refund, a review, a plan or a decline. A review is a task node: it goes to whoever has the `approve-refund` capability with a high enough limit, chosen from three demo people (and, with `--autonomy`, a `refund-approver` agent for amounts up to 70). A wrong item goes to a plan node: a `returns-planner` agent checks the order and the stock, then writes the steps (reserve a replacement, or refund) and the engine checks, guards and runs them. The workflow then calls a warehouse tool over MCP, waits for a carrier (an external task) and a parcel-received event, has one of five simulated robots shelve the parcel (a task node for robots), and settles after a timer. Every third request arrives as a `return-requested` event, which a trigger turns into a workflow, and a schedule starts a `stock-check` workflow every two minutes. A returns-assistant agent answers customer chats in parallel. Built-in traffic starts a request every 6 seconds; built-in reviewers act as the three people and answer their tasks, and now and then one turns a task down so it moves to the next person.

### One request at a time

`./run-example.sh --manual` starts no traffic, pauses the stock check and leaves approvals to you. The viewer opens on the work map: every agent, tool, person and robot, with a dashed line wherever one may hand work to another. Each kind of participant has its own icon, and each agent its own colour, which its lines, moving dots and steps share. Click a box to see what it is, whom it hands work to and who hands work to it.

Press a button above the map to start one request. A description of the request appears beside the map, and under it each hand-over as it happens, numbered as on the map.

| Button | What it shows |
| --- | --- |
| Broken item, small amount | One agent decides, and the workflow does the rest: refund, label, courier, robot |
| Broken item, large amount | The agent runs two checks at once, then a person has to approve. The work stops until you press **Approve** or **Reject** |
| Wrong item sent | Two agents: one sorts the request, the other writes the steps the workflow then runs |
| Changed their mind | The agent checks the customer's past returns, and the workflow declines |
| Chat: where is my order? | An agent asks another agent |
| Chat: please refund me | An agent wants to refund more than 50, so it stops and asks finance |

Tick **one step at a time** to move the map on with **Next**. Only the map waits; the system carries on, and a review left unanswered for two minutes goes to the returns lead. With a real model, an agent may choose differently from the table.

**Approve** and **Reject** on the map need no sign-in and check no role or limit. The decision is recorded in the name of the person holding the task, with the note "Approved in the dev viewer" or "Rejected in the dev viewer". They are off unless an application runs the viewer in demo mode and its `DemoControls.answersTasks()` returns true, as this example does. Real approvals belong in the console.

### What to look at in the viewer

| Tab | Try this |
| --- | --- |
| Floor | The first screen. Each cluster node is a band, and every live workflow instance, session and robot is a dot in it, coloured by state. Along the top: sessions active, workflows running, tasks for people, robots busy, tokens per minute and spend today, each with its last 15 minutes. Hover a dot for its id, click it to open it. With `--cluster 3`, press **Stop node** on a worker band. The JVM halts at once. Its dots wait in a "No node yet" band and then fly to the other nodes as their entities start there, carrying on from their last finished step. A panel then counts what moved, the workflow steps redone (read from the journal; 0 is expected) and the model calls made again because they were in flight, and each moved instance's graph marks the step it resumed. In demo mode a scenario panel sits above the cost strip: a traffic slider (1–50 return requests a minute), Stop a node, Robot fault, Run an agent out of budget and Restore the budget, Replay a session with another model, and Send five large refund requests, each with a caption saying what to watch. `#/floor?simulate=1000` draws 1,000 simulated entities instead, with a working Stop node. |
| Work map | Who works with whom: triggers, workflow types, agents, tools, systems, people and robots. A dashed line is a link that exists; a solid one carried work in the last 1, 5 or 15 minutes. Click a box to see what it is and who it works with. A pulse runs along an edge each time. Click an edge for the instances that used it, then **follow** one to number its journey: started, classified by an agent, tools, a person's review, a robot's shelving. |
| Workflows | Pick an instance. The graph colours each node as it runs: blue running, amber waiting, green finished. Click a node or a step to open the step drawer: who did it, each attempt, the decision, the input and output, and for **Classify** the path the agent took inside it (which tools it chose at each model call, retries, and its answer). The workflow is fixed; the agent's path is not, and it differs between instances. The review node shows who holds the task. On a **Resolve a wrong item** step, **Show the plan here** draws the plan the agent wrote under the graph, with the approval and undo steps the engine added. The timeline shows where the time went, with waits hatched. Drag the slider, or press **Play**, to see the instance as it was at each event. The header shows what started the instance (a trigger, a plan, or the application). |
| Sessions | One agent session's path as a graph (each model call, the tools it chose, approvals, the outcome), then tokens and cost per call, then the turn's calls: model calls, tool calls and calls to other agents on one time axis, each call to another agent opening into that agent's turn (chats that ask "where is my order" call `carrier-desk`), then the transcript: the input, each reply, tool calls with their arguments and results, approvals and who decided, and the answer. Chats that ask for a refund above 50 show the approval between the model's choice and the refund. The example turns on `showPayloads`, so the text is shown; by default the viewer shows only ids, names, counts and costs. |
| Participants | Cards for the three people, the agents and the five robots: presence, open tasks and the oldest one's age, capabilities with their limits, each agent's version and spend today against its daily budget, and each robot's last report and position on a bay grid. A task that moves to another person flies to their card. The triggers count down to their next run. In demo mode, **fault** makes a robot's next task fail (the step moves to another robot) and **disconnect** takes it offline. With `--cluster 3`, these buttons act on the first node's copy of the simulated fleet, so they affect only robots whose entity runs there. |
| Replay | Pick a finished workflow, choose model `demo-v2` and run a step replay or a run replay. `demo-v2` refunds changed-mind returns up to 60 instead of 30, so replays of those requests show where the new model turns off. |

The activity strip at the bottom shows every event as it is persisted, as a short sentence: ids, names, counts and costs only.

Every view has a link that can be pasted, such as `#/workflows/<instance>` or `#/sessions/<type|id>`. The search box (`/`) finds instances and sessions by id, workflow or agent name, and subject id. **Pause** (`p`) holds the screen still while you explain it; notices that arrive meanwhile are applied on resume. **Projector** (`t`) switches to a dark theme with larger text. Keys `1` to `6` switch views, and `?` lists the keys.

### A five-minute demo

Start `./run-example.sh --cluster 3` and open the viewer on a projector (`t` for the projector theme). Each step names what to point at.

1. **Everything at once (1 min).** The floor: three node bands, one dot per live workflow, session and robot, and the counters along the top. Raise traffic with the scenario panel and watch the dots and counters climb.
2. **Who works with whom (1 min).** Press `2` for the work map. Follow edges from the trigger to the workflow, to the classifier agent, to the finance inbox, to a person and a robot. Click an edge to list its latest instances, then **Follow** one to number its journey on the map.
3. **Inside one instance (1 min).** Open that instance (`3`). Click a step for the drawer: who did it, the decision, the input and output. Drag the scrubber back to show the instance as it was.
4. **Agents working together (1 min).** Press `4` and open a `returns-assistant` chat that asked "where is my order". The calls show the assistant's model calls, its call to `carrier-desk`, and inside it the carrier agent's own model and tool calls, on one time axis.
5. **A node fails (1 min).** Back on the floor, press **Stop a node**. The band is outlined, then its dots fade and move to the other nodes. The panel under the canvas counts what moved: steps redone 0, and model calls made again because they were in flight. Open a moved workflow: the step it was in is marked "↻ resumed".

With time left: **Send five large refund requests** (five approvals appear for finance), **Run an agent out of budget** (its bar turns red and its turns stop; **Restore the budget** after), and **Replay a session with another model** (the Replay view opens with both paths side by side).

The viewer works from the keyboard: `1`–`6` for views, `/` to search, `p` to pause, `t` for the theme, `?` for the list; Tab reaches graph nodes, call rows and steps, and Enter opens them. With the system setting for reduced motion, dots jump instead of flying and the map draws no pulses.

### The console

The example also runs the governance console at http://127.0.0.1:8092/. Sign in as one of the made-up development users, all with the password `dev`:

| User | Role |
| --- | --- |
| `ana` | admin |
| `pia` | policy admin |
| `olu` | operator |
| `finn` | approver for the finance inbox, up to 500 |
| `vic` | viewer |

Run with `--no-auto-review` so approvals stay open, then press **Send five large refund requests** in the viewer's scenario panel. Sign in as `finn` and open **Approvals**. Each approval says what the agent wants to do, why it asked (the rule and the values it compared), what the agent said, the data it used, and what approving or rejecting does. From the keyboard: `j` and `k` move, `a` approves, `r` rejects with a reason, `e` edits the arguments in a form built from the tool's schema, `d` delegates, `c` claims and `x` selects several calls to the same tool for one approval. A decision lands as a seal with your name. On a phone the inbox is one column, with the buttons kept at the bottom. `⌘K` (or Ctrl+K) opens the command palette.

Sign in as `pia` and open **Policies**. Each agent has four autonomy levels, Suggest, Approve, Limited and Full, and beside each one the number of the last 7 days' calls it would have asked about, recounted from the journal. Limits, skill settings such as `refundLimit`, daily budgets, tool switches and blocked models are edited in place. Changes collect in a draft that shows the diff and what the draft would have done to recent calls; applying it needs a reason, and the page then says when every node has the new version. A change that gives agents more room, such as a higher autonomy level or a higher limit, is sent for review: it applies only after another policy admin (sign in as `ana`) approves it under **Reviews and schedule**, and the proposer cannot approve their own. Any change can also be set for a later time. The example's notifier writes new approvals, reviews and alerts (a failed instance, a paused agent, an agent past 80% of its daily budget) to the log. **History** lists every version with its diff, and any version can be made current again. **Agents** shows each agent's state, version, autonomy, spend, turns, failures and slowest turns today, and one agent's versions side by side, its recent turns with links into the viewer, and where each part of its configuration came from. As `olu` you can pause an agent with a reason, resume it, or roll it back.

**Workflows** lists instances by workflow, status (including those with no progress for 30 minutes), age and subject. An instance's page draws its graph with each step's state, lists its attempts, and lets an operator cancel the instance, retry or skip a step, or reassign its open task, each with a reason. A workflow's spec page compares a version with the one before it on the graph. **Participants** shows people with their presence and open tasks, robots with their last report (pause and resume), and triggers with their next run (pause, resume, run now). **Audit log** searches by who, what, target, reason and dates, shows the before and after of each entry, and exports the same search as CSV. As `ana`, **Erase data** shows what is stored about a data subject before erasing it, and asks for the subject id typed out.

To change a workflow, sign in as `pia`, open **Workflows**, choose **Return request** and press **Edit a new version**. Click a step to change it in a form: its agent or tool, conditions and amounts, who takes a task, time limits, tries, and what comes next. Press a **+** on a line to add a step there, or **Remove** to take one out. Each change is checked against the application's agents, tools and systems, and problems are marked on their steps. For example, choose **Refundable?**, change 50 to 80 in the second condition, press **Publish** and give a reason. New return requests of up to 80 are then refunded without a review; requests already running keep their version. **Edit as JSON** shows the same draft as text. A draft is kept while you look at other pages in the console and is lost if you reload the browser. The example's database is temporary, so published versions are gone when it stops.

### Options

| Option | Effect |
| --- | --- |
| `--manual` | Start nothing, pause the stock check and leave approvals open; start requests from the work map. Turns on demo mode. |
| `--cluster N` | Run N nodes: this JVM and N-1 worker JVMs. Turns on demo mode. |
| `--rate SECONDS` | Start a return request this often (default 6) |
| `--no-traffic` | Start nothing |
| `--no-auto-review` | Leave human tasks open |
| `--autonomy` | Let the `refund-approver` agent take reviews up to 70. The spec does not change; only the assignment policy does. |
| `--demo` | Demo mode without `--cluster`. **Stop node** appears only on other nodes, never on the viewer's own. |
| `--viewer-port`, `--mcp-port`, `--console-port` | Defaults 8090, 8091 and 8092 |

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

159 tests. The Postgres tests start their own embedded Postgres. Add `--rerun` to run them again when nothing has changed.

| Module | Tests | Covers |
| --- | --- | --- |
| core: AgentSessionTest | 23 | Tools, approvals (ask above a limit, reject, propose only), output schema retry, budgets per call, session and day, durability rules 2 and 3 after a crash, pause, resume, rollback, fallback model, streaming, summarising history, guardrails, repeated turn ids, erasure |
| core: WorkflowTest | 14 | Every node type, retries then onError, parallel and join, compensation, a non-idempotent tool sent to a person after a crash, version pinning, validation, cancel |
| core: DirectoryTest | 5 | Role and person inboxes, delegation, register, update, retire and find, presence kept out of the journal and surviving the loss of one node of three |
| core: TaskNodeTest | 9 | The same directory state gives the same choice, a crash after assignment offers the task once, declines move the task on and never back, going away hands tasks on, escalation by capability, the policy alone moves a step between an agent and a person, limits in the `when` expression, no names in the journal, validation |
| core: TriggerTest | 5 | An event published twice starts one workflow, an event starts a session, schedules on time with a test clock, missed runs run once or skipped and never fired twice, cron |
| core: RobotTest | 5 | A task done only when the robot reports done, a fault moves the task to another robot and the work is recorded once, commands queued while offline then sent or expired, a thousand position reports write nothing to the journal, stale state after a restart |
| core: PlanNodeTest | 7 | A plan recorded once and resumed after a crash without asking the planner again, a plan that breaks the rules sent back then failed, the engine's approval before a refund, compensation of steps a plan ran, re-planning only the remaining work, plan approval with an edited plan checked again, replay reporting the plan difference |
| core: SerializationTest | 5 | Commands and state that cross nodes keep their null fields null |
| core: AgentCallTest | 13 | Agents calling agents: answers, several calls at once, timeouts, loops and depth, handoff, starting without waiting, picking by capability, spend caps, approval first, a crash during a call |
| core: SkillsTest | 20 | Skills, profiles and their merge rules, hooks at every point, settings set in code, on-demand loading, and a skill read from a folder running in an agent with the test kit comparing recorded calls |
| core: SkillFolderTest | 5 | `SKILL.md` folders from the class path and from disk, skipped scripts and links, every front-matter problem at once, and the skill test kit's scenarios, hooks and problems |
| governance: GovernanceTest | 19 | Roles and scopes on every control, audit entries, reasons, autonomy and revert, stale versions, tool switches, budgets, blocked models, skill settings, rollouts, step retry and skip, paused triggers and robots, a policy change reaching every node of a 3-node cluster, and a node without the add-on reported by the other |
| governance: PolicySkillsTest | 2 | Skill settings and hooks set in the policy reach the next turn |
| governance: GovernanceSerializationTest | 1 | Policy versions and audit entries survive the journal |
| console: ConsoleTest | 5 | Sign-in, CSRF, approvals within scope, policy preview, apply and revert, workflows and erasure, second review and scheduled changes, what a workflow step can use |
| core: ReplayTest | 6 | Step replay with the same and a different model, run replay divergence, replay writes nothing, expressions |
| postgres | 2 | Full restart on a new actor system recovers a waiting workflow and its human task; payload write, read and erase |
| langchain4j | 5 | The gateway against fake LangChain4j models |
| mcp | 4 | MCP endpoint over HTTP with scopes, 401 without a token, MCP tools used by an agent, MCP over stdio with a child process |
| grpc | 1 | gRPC tool service in process |
| viewer | 3 | Every viewer endpoint and the event stream, the full work map before work moves, and work started and answered by hand |

## Modules

| Module | Directory | What it holds |
| --- | --- | --- |
| `durable-agents-core` | durable-agents/core | Agents, tools, approvals, budgets, controls, task inbox, workflow engine, replay, payload store interface, activity feed, OpenTelemetry spans and metrics |
| `durable-agents-postgres` | durable-agents/postgres | Journal, snapshot and payload tables for pekko-persistence-r2dbc; Postgres payload store; `DevPostgres` (embedded Postgres for development) |
| `durable-agents-langchain4j` | durable-agents/langchain4j | Model gateway over LangChain4j chat models, streaming and blocking |
| `durable-agents-mcp` | durable-agents/mcp | MCP client (HTTP and stdio) whose tools register as agent tools; MCP endpoint on Pekko HTTP that publishes a tool registry |
| `durable-agents-grpc` | durable-agents/grpc | The gRPC tool contract (`durableagents/tool/v1/tool_service.proto`), a client tool source and a server |
| `durable-agents-viewer` | durable-agents/viewer | The read-only dev viewer: SVG and server-sent events on Pekko HTTP |
| `durable-agents-console` | durable-agents/console | The governance console: a JSON API under `/api/v1` and a Preact page built with Vite, for approvals, controls, policies and the audit log |
| `durable-agents-example` | durable-agents/example | The returns desk above |

### Using the library

The library modules are not on Maven Central yet. To use them from another project on the same machine, install them in the local Maven repository (`~/.m2/repository`):

```bash
./gradlew publishToMavenLocal
```

Then add `mavenLocal()` to that project's repositories and depend on the modules you need. Each one brings its own dependencies (Pekko, Jackson and the others) through its POM:

```kotlin
repositories { mavenLocal(); mavenCentral() }
dependencies {
    implementation("io.durableagents:durable-agents-core:0.1.0-SNAPSHOT")
    implementation("io.durableagents:durable-agents-postgres:0.1.0-SNAPSHOT")   // optional modules as needed
}
```

The library modules are `core`, `governance`, `postgres`, `langchain4j`, `mcp`, `grpc`, `viewer` and `console`; `example` is not published. The console needs `governance`; the viewer works without it. Pekko is a normal dependency, because the API takes Pekko types such as `ActorSystem`. An application that already uses Pekko should import `pekko-bom` so that every Pekko module resolves to one version.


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

Participants, triggers and robots are set on the same builder:

```java
        .people(StaticPersonDirectory.of(new Person("asha", "Asha", List.of(Capability.of("approve-refund", limits)), "desk")))
        .assignmentPolicy(AssignmentPolicy.NO_AGENTS)   // or AS_DECLARED to let agents take task nodes
        .trigger(Trigger.onEvent("return-requested").named("return-requested").startWorkflow("return-request").build())
        .trigger(Trigger.cron("0 6 * * *").named("morning-check").startWorkflow("stock-check").build())
        .fleet(myRobotType, myFleetConnector)

runtime.tasks().pendingFor(ParticipantId.person("asha"));
runtime.tasks().decline(taskId, "person:asha", "On a call");
runtime.directory().setPresence(ParticipantId.person("asha"), Presence.State.AWAY);
```

Agents can call other agents as tools. `ask_` waits for the answer, `start_` doesn't wait, and `hand_off_to_` passes the conversation on. The caller sets limits on depth, spend and time, and can require approval:

```java
        .agent(AgentDefinition.builder("support", "1")
                .agent("pricing")                                              // ask_pricing
                .agent(AgentCall.to("returns").mode(AgentCall.Mode.HANDOFF))   // hand_off_to_returns
                .agent(AgentCall.withCapability("approve-refund").maxSpend("0.50"))
                ...
```

Skills group tools with their instructions and settings. Profiles share skills, rules, hooks and the model across agents. Hooks run at fixed points in a turn and can deny, change or send for approval:

```java
        .skill(Skill.builder("refunds", "1")
                .section("refunds", "Refunds", "Refunds up to {{settings.refundLimit}} go through at once.")
                .setting("refundLimit", "number", 50)
                .tool("issue_refund", ApprovalRule.above("args.amount > settings.refundLimit", "finance"))
                .build())
        .profile(AgentProfile.builder("returns-desk", "1").model("demo", null).skill("orders")
                .hook(Hooks.beforeToolCall("no-big-refunds", (ctx, tool, args) -> args.path("amount").asInt() > 500
                        ? HookDecision.deny("Too large") : HookDecision.proceed()))
                .build())
        .agent(AgentDefinition.builder("assistant", "1").extend("returns-desk").skill("refunds").prompt(...).build())
```

Every hook decision is recorded as a `HookApplied` event, and each turn records the skills it ran with. A skill marked `onDemand()` is only listed in the prompt. The model loads it with `use_skill` when a case needs it. A skill can also be a folder in the layout of Claude's Agent Skills: a `SKILL.md` whose front matter gives the name, version, settings and tools with their approval rules, followed by the instructions, with text files beside it as resources. `SkillFolder.read(path)` or `SkillFolder.fromClasspath("skills/refund-desk")` returns an ordinary `Skill`. Only text is read; scripts in the folder are never run. `SkillTestKit` checks one skill without a model: the instructions with settings filled in, problems such as a condition that does not parse, what each tool call would do under the skill's rules and hooks, scenarios from the folder's `tests/*.json`, and which calls recorded in real sessions a new setting would have treated differently:

```java
SkillTestKit kit = SkillTestKit.of(SkillFolder.read(Path.of("skills/refund-desk")));
kit.run(SkillTestKit.scenarios(Path.of("skills/refund-desk/tests"))).assertPassed();
var calls = kit.settings(Json.object().put("limit", 30)).recorded(runtime, "desk", since, List.of(), 200);
``` See [agent-skills-plan.md](docs/agent-skills-plan.md) and [agent-calls-plan.md](docs/agent-calls-plan.md) for what is built.

Governance is an add-on module, `durable-agents-governance`. Without it, agents and workflows run exactly as their definitions say, and core still has plain controls with no roles or audit: `agents().pause`, `agents().cancel`, `workflows().retryStep` and `skipStep`, `tasks().reassign`. With it, a policy changed while the cluster runs sets autonomy, approval rules, limits, budgets, tool and model switches, skill settings, rollouts, policy hooks and paused triggers and robots, and every control checks the caller's role and scope and writes an audit entry. The console is built on it. Every node must add it; a node that runs different extensions from the others is logged as an error and listed by `runtime.extensionDifferences()`.

```java
DurableAgents runtime = DurableAgents.builder(system)
        .extension(Governance.extension())          // or Governance.extension(myAuditLog)
        ...
        .start();
Governance governance = Governance.of(runtime);

Principal ola = Principal.of("ola", RoleGrant.of(ConsoleRole.OPERATOR));
governance.pauseAgent(ola, "returns-assistant", "refund spike");
governance.retryStep(ola, "return-R-1", stepKey, "carrier API was down");
governance.changePolicy(admin, List.of(new PolicyChange.SetAutonomy("returns-assistant", Autonomy.APPROVE)), -1, "new prompt");
governance.audit(admin, AuditQuery.lastDays(7).by("ola"));
```

See [governance-console-plan.md](docs/governance-console-plan.md) for what is built.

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
| An agent stops when its budget runs out | Each model call's maximum reply size is cut to what the per-call, session and daily budgets have left, and the daily budget reserves that reply before the call. Budgets therefore hold, within the error of the input token estimate, also when sessions run at once. A call with room for fewer than 32 reply tokens is refused; a call that finds the day's room held by calls still in flight waits for them. | A long answer can be cut off when a budget is nearly spent. Budgeted calls ask for at most 4096 reply tokens unless a per-call budget sets fewer. |
| Participants: one entity per person | No person entity. A task's own entity holds its offer, acceptance and delegate; presence and workload are in Distributed Data; registrations are in the directory entity | Presence changes often and need not survive a restart. Workload counts are approximate after a full cluster restart. |
| Robots accept, queue or refuse tasks | A robot with a task is busy. When every robot with the capability is busy, the task goes to the role inbox named after the capability | Waiting for a free robot is not built |
| Plan node (proposal) | Built as proposed, except: the failed plan's own compensation runs before a re-plan; the viewer opens a plan as its child instance; the rules that plan expressions read only input and earlier outputs, and that plans carry no free text, are not enforced | |
| Version 1 done when: killing a node mid-workflow passes a test | A full-restart test in the Postgres module, plus the manual Stop node demo | There is no automated multi-JVM kill test yet |

The example also sets two cluster options for a small demo cluster: split brain resolver `keep-majority` with `stable-after = 5s`, and the sharding coordinator's `write-majority-plus` and `read-majority-plus` set to 0. While a stopped node is unreachable (about 10 seconds), the coordinator logs warnings that it cannot update its state. They stop once the node is removed. With `--cluster 3`, each sharded entity type also logs this warning once about 4 seconds after start-up, while the worker nodes' shard regions register; the retry that follows succeeds.

## Not built

- Long-term memory (Postgres with pgvector). Version 1.1 in the spec. Session history and summarising are built.
- Publishing to Maven Central; the release plan's later steps.
- The commerce kit criteria for version 1 (the kit's milestone 1 running on the library). The kit is not in this repository.
