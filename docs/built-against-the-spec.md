# What is built, against the spec

Moved from the README: the test suites and what they cover, where the library differs from the [functional spec](Kin%20functional%20spec.md), and what is not built.

## Run the tests

```sh
./gradlew test
```

If `java` is not on your `PATH`, set `JAVA_HOME` first; see [Contributing](../website/docs/contributing.md#build-and-test).

252 tests. The Postgres tests start their own embedded Postgres. Add `--rerun` to run them again when nothing has changed.

| Module | Tests | Covers |
| --- | --- | --- |
| core: AgentSessionTest | 23 | Tools, approvals (ask above a limit, reject, propose only), output schema retry, budgets per call, session and day, durability rules 2 and 3 after a crash, pause, resume, rollback, fallback model, streaming, summarising history, guardrails, repeated turn ids, erasure |
| core: WorkflowTest | 15 | Every node type, an event step whose correlation gives no key, retries then onError, parallel and join, compensation, a non-idempotent tool sent to a person after a crash, version pinning, validation, cancel |
| core: DirectoryTest | 5 | Role and person inboxes, delegation, register, update, retire and find, presence kept out of the journal and surviving the loss of one node of three |
| core: HeldUntilReadyTest | 1 | No session, workflow or trigger starts before an extension's settings are loaded, and what arrived meanwhile then runs |
| core: TaskNodeTest | 10 | With `waitForFree` a task waits for a person and stays out of the role inbox, the same directory state gives the same choice, a crash after assignment offers the task once, declines move the task on and never back, going away hands tasks on, escalation by capability, the policy alone moves a step between an agent and a person, limits in the `when` expression, no names in the journal, validation |
| core: TriggerTest | 5 | An event published twice starts one workflow, an event starts a session, schedules on time with a test clock, missed runs run once or skipped and never fired twice, cron |
| core: RobotTest | 13 | A robot that reconnects without its task gets it again with the same key and a task the entity closed is cancelled, milestones recorded once and handed to the workflow, pause and resume sent to the robot with a waiting task given after the resume, A task done only when the robot reports done, a fault moves the task to another robot and the work is recorded once, commands queued while offline then sent or expired, a thousand position reports write nothing to the journal, stale state after a restart, a robot enrolled at run time with its done update acknowledged after it is recorded, an unknown robot type refused, a retired robot's task moved to another robot, the silence limit, a failed send tried again then given up |
| core: PlanNodeTest | 7 | A plan recorded once and resumed after a crash without asking the planner again, a plan that breaks the rules sent back then failed, the engine's approval before a refund, compensation of steps a plan ran, re-planning only the remaining work, plan approval with an edited plan checked again, replay reporting the plan difference |
| core: SerializationTest | 5 | Commands and state that cross nodes keep their null fields null |
| core: AgentCallTest | 13 | Agents calling agents: answers, several calls at once, timeouts, loops and depth, handoff, starting without waiting, picking by capability, spend caps, approval first, a crash during a call |
| core: SkillsTest | 21 | Skills, profiles and their merge rules, hooks at every point, erasing what a hook replaced, settings set in code, on-demand loading, and a skill read from a folder running in an agent with the test kit comparing recorded calls |
| core: SkillFolderTest | 5 | `SKILL.md` folders from the class path and from disk, skipped scripts and links, every front-matter problem at once, and the skill test kit's scenarios, hooks and problems |
| governance: GovernanceTest | 30 | Roles and scopes on every control, audit entries and which of them a scope shows, the part of the policy a scope shows, reasons, autonomy and revert, stale versions, tool switches, budgets, blocked models, skill settings, rollouts, step retry and skip, paused triggers and robots, a policy change reaching every node of a 3-node cluster, a node without the add-on reported by the other, an approver's limit on edited and unreadable amounts, a revert that waits for review, and a day of audit entries larger than one message |
| governance: PolicySkillsTest | 2 | Skill settings and hooks set in the policy reach the next turn |
| governance: GovernanceFailureTest | 4 | An action not taken when the audit log is down, its outcome written again, pausing and cancelling done all the same, no turn before the policy is read, and a lost policy update read on the timer |
| governance: GovernanceSerializationTest | 1 | Policy versions and audit entries survive the journal |
| console-mcp: ConsoleMcpTest | 4 | The console over MCP: tools offered by group and role, 401 without a valid token, actions checked and audited with `via` `mcp`, a refusal outside the caller's scope, a proposal that waits for a second person, payloads and deciding off until turned on |
| console: ConsoleTest | 11 | Sign-in, CSRF, approvals within scope, an agent page for a viewer scoped to that agent, the workflow pages for people scoped to one workflow, a live feed that names nothing, people and robots hidden from scoped roles on Home and in search, policy preview, apply and revert, workflows and erasure, second review and scheduled changes, what a workflow step can use, opened approvals and exports recorded, and a role taken away in an open session |
| core: ReplayTest | 6 | Step replay with the same and a different model, run replay divergence, replay writes nothing, expressions |
| postgres | 2 | Full restart on a new actor system recovers a waiting workflow and its human task; payload write, read and erase |
| langchain4j | 5 | The gateway against fake LangChain4j models |
| mcp | 4 | MCP endpoint over HTTP with scopes, 401 without a token, MCP tools used by an agent, MCP over stdio with a child process |
| grpc | 1 | gRPC tool service in process |
| robot-gateway: RobotGatewayTest | 6 | A robot over the `RobotLink` protocol in process: enrolled on connect, a task assigned, acknowledged and done with the update acknowledged after it is recorded, refused tokens and fleets, an unacknowledged command sent again with the same key, heartbeats and the silence limit, a second connection replacing the first, a retired robot refused |
| robot-gateway: RobotGatewayClusterTest | 2 | Two nodes: a command sent on one reaches a robot connected to the other, and a workflow started on one is finished by that robot |
| robot-testkit: RobotTestKitTest | 5 | The test kit's robot against the development server on a real port: a handler robot, milestones in the result, a task sent again after a restart and done once, a result delivered after the link comes back, pause and resume, a robot that says it is paused told to resume, a wrong token |
| vda5050: Vda5050ConnectorTest | 5 | A simulated AGV takes an order from a task node and its state closes the step, each node reached is a milestone, a failed action moves the task to another AGV, pause, resume and cancel as instant actions, an input with no route fails the task, an order the AGV does not show is sent again with the same order id |
| vda5050: Vda5050BrokerTest | 1 | The same exchange over a real MQTT broker (Moquette) with Eclipse Paho on both sides, and the AGV's `OFFLINE` message taking the robot offline |
| viewer | 3 | Every viewer endpoint and the event stream, the full work map before work moves, and work started and answered by hand |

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
| Robots accept, queue or refuse tasks | A robot with a task is busy. When every robot with the capability is busy, the task goes to the role inbox named after the capability, or waits for a free robot when the node sets `assignTo.waitForFree` | A robot holds one task; the wait is on the workflow's side and asks again on a timer |
| Plan node (proposal) | Built as proposed, except: the failed plan's own compensation runs before a re-plan; the viewer opens a plan as its child instance; the rules that plan expressions read only input and earlier outputs, and that plans carry no free text, are not enforced | |
| Version 1 done when: killing a node mid-workflow passes a test | A full-restart test in the Postgres module, plus the manual Stop node demo | There is no automated multi-JVM kill test yet |

The example also sets two cluster options for a small demo cluster: split brain resolver `keep-majority` with `stable-after = 5s`, and the sharding coordinator's `write-majority-plus` and `read-majority-plus` set to 0. While a stopped node is unreachable (about 10 seconds), the coordinator logs warnings that it cannot update its state. They stop once the node is removed. With `--cluster 3`, each sharded entity type also logs this warning once about 4 seconds after start-up, while the worker nodes' shard regions register; the retry that follows succeeds.

## Not built

- Long-term memory (Postgres with pgvector). Version 1.1 in the spec. Session history and summarising are built.
- Publishing to Maven Central; the release plan's later steps.
- The commerce kit criteria for version 1 (the kit's milestone 1 running on the library). The kit is not in this repository.
