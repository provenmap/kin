# Data centre example: phased plan

Written 2026-12-30. A second runnable example beside the returns desk (`kin/example`), built one phase at a time.

It has two purposes besides the example itself:

1. Check the documentation. Each phase starts from the docs pages, and anything wrong, missing or unclear goes into [Docs findings](#docs-findings).
2. Learn the code. Each phase names the classes to read before writing anything.

## The scenario

A data hall has rows of GPU racks. Each row is cooled by a cooling unit, and each rack is fed by a power unit (PDU). A rack reports an inlet temperature out of range. An agent works out why. The workflow then does one of three things:

| Cause | What the workflow does |
| --- | --- |
| `sensor_fault`: one sensor disagrees with its neighbours | Sends an inspection robot to scan the rack. If the scan is normal, opens a ticket for the sensor and ends. If the scan is hot, treats it as `cooling_drift` |
| `cooling_drift`: the row's cooling unit is running warm | Raises that unit's fan speed, then waits for the rack to report normal |
| `cooling_failed`: the unit has stopped | Sends a technician and caps the rack's power at the same time. If the rack is still hot, asks the capacity owner to approve draining it, then has the job scheduler drain it |

The cooling units, the PDUs and the inspection robots are fleets in Kin's sense: one entity per device, holding what the device last reported. Commands to a device are tasks with an idempotency key. Kin sends a robot a task and waits for its report; navigation and emergency stop stay on the robot. The job scheduler is an outside system, reached through an `external` node.

It runs offline with a scripted model, simulated devices and an embedded Postgres, like the returns desk.

## How each phase runs

1. Read the docs pages listed for the phase, on http://localhost:3030/.
2. Say what we expect the code to do, from the docs alone.
3. Read the listed classes and compare.
4. Write the phase's code.
5. Run it and do the checks listed under "Done when".
6. Record every difference between docs and code in [Docs findings](#docs-findings).

One phase is one commit. We do not start a phase until the one before it runs.

## Phases

### Phase 0: Run the returns desk by hand

No code. This gives us the baseline to compare against.

| | |
| --- | --- |
| Do | `./run-example.sh --manual`, then follow "Broken item, large amount" and "Wrong item sent" in the dev viewer at http://127.0.0.1:8090/ |
| Docs | Get started: Run the example. Concepts: How it works |
| Code | `kin/example/.../Main.java` (`runMain`, `buildLayer`), `return-request.json` |
| Done when | We can name, for one request, each journal event the viewer shows and the node of `return-request.json` it came from |

### Phase 1: A new module with the triage agent

| | |
| --- | --- |
| Build | Module `kin/example-datacenter` (`:kin-example-datacenter` in `settings.gradle.kts`), with `Main`, an embedded Postgres, a scripted model and the dev viewer. Three read-only tools: `rack_telemetry` (inlet temperatures and power draw), `cooling_unit_status`, `change_log` (recent maintenance). Agent `alert-triage` with a typed result: `cause` (`sensor_fault`, `cooling_drift`, `cooling_failed`) and a one-sentence reason |
| Docs | Get started: Add it to your project, Your first agent. Concepts: Agents and sessions. Guides: Tools and approvals, Testing |
| Code | `Kin.java`, `agent/AgentDefinition.java`, `tool/ToolRegistry.java`, `model/ScriptedModelGateway.java`, `agent/internal/AgentSessionEntity.java` |
| Done when | Three start buttons in the viewer ask the agent about three racks and each returns the right cause. One test asserts the same with the scripted model |

### Phase 2: The workflow, without devices

| | |
| --- | --- |
| Build | `rack-overheat.json`: an agent node, a decision on `cause`, and three ends. The `sensor_fault` branch calls an `open_ticket` tool. The other two call a placeholder `log_action` tool for now |
| Docs | Get started: Your first workflow. Concepts: Workflows, Durability. Reference: Graph spec |
| Code | `workflow/NodeSpec.java`, `workflow/SpecValidator.java`, `workflow/internal/WorkflowEntity.java`, `expr/JsonataExpressionEngine.java` |
| Done when | Each of the three inputs ends on its own end node. Publishing a spec with a deliberate mistake is refused with the message the Graph spec page says it will give |

### Phase 3: Cooling units as a fleet

| | |
| --- | --- |
| Build | `CoolingUnit`, a `RobotType` whose state is supply temperature, fan speed and status, and a simulated `FleetConnector` with one unit per row. The `cooling_drift` branch becomes a `task` node with capability `set-fan-speed`, sent to the unit of the rack's row |
| Docs | Concepts: Participants. Guides: Robots. Reference: Failure kinds, Limits |
| Code | `robot/RobotType.java`, `robot/FleetConnector.java`, `robot/SimulatedFleet.java`, `robot/internal/RobotEntity.java`, `participant/internal/Assigner.java` |
| Done when | The fan-speed task reaches the right unit and the step ends only when the unit reports done. Taking the unit offline fails the step with `ROBOT_OFFLINE` after 30 seconds. A done report sent twice is recorded once |

How to send a task to the unit of one row: `assignTo.when` can read `participant.id` (in the form `robot:<id>`), `participant.kind` and `participant.location`. Each unit's location is its row, so `"when": "participant.location = input.row"` should work. Confirm this first in the phase.

### Phase 4: The inspection robot

The `sensor_fault` branch no longer closes an alert on the agent's word alone. A robot with a thermal camera scans the rack first.

| | |
| --- | --- |
| Build | `InspectionRobot`, a second `RobotType`: its state is position, battery and current task, and its done report carries the temperature it measured. A simulated fleet of three robots per hall that report position and battery every second. On `sensor_fault`, a `task` node with capability `inspect-rack`, limited to robots in the rack's hall, with `retry`. A decision after it: a normal scan goes to `open_ticket`, a hot scan goes to the `cooling_drift` branch |
| Docs | Guides: Robots (all of it, including "When things go wrong"). Operate: Dev viewer (the Floor tab) |
| Code | `robot/SimulatedFleet.java` in full, `robot/TaskUpdate.java`, `robot/internal/RobotEntity.java`, `Assigner.pick` (how it chooses among several) |
| Done when | The least loaded free robot gets the task. A robot with battery under its limit is passed over (`canTake`). A fault mid-task gives the task to another robot and the scan is recorded once. With all three busy, the task lands in the `inspect-rack` role inbox. A thousand position reports add nothing to the journal |

Two things to confirm first in the phase:

- `SimulatedFleet` cannot be reused as it is: its done report always says "shelved" and carries no measurement. We write our own connector, modelled on it.
- That a robot's done report reaches the workflow as the step's result, so the decision can read the measured temperature (for example `state.inspect.temperature`). The docs do not say what a robot task's result looks like.

### Phase 5: Alerts and recovery as events

| | |
| --- | --- |
| Build | A simulated rack sensor feed publishes `rack-hot`, keyed by rack id, when an inlet reading crosses its threshold; an event trigger starts the workflow. After the fan-speed task, an `event` node waits for `rack-normal` for that rack, with a timeout that leads to the `cooling_failed` branch. A second workflow, `unit-heartbeat`, runs on a schedule and lists cooling units that have gone silent |
| Docs | Guides: Triggers and events |
| Code | `trigger/Trigger.java`, the `EventSource` interface, `Workflows.publishEvent`, the event and timer handling in `WorkflowEntity.java` |
| Done when | The same alert published twice starts one instance. A rack that recovers ends the workflow; one that does not goes to the `cooling_failed` branch when the timeout passes |

One thing to design for: the Triggers page says a step only sees events published while it waits. A rack that recovers before the workflow reaches the `event` node would be missed, so the workflow reads the rack's current temperature before it waits.

### Phase 6: The technician and the capacity owner

| | |
| --- | --- |
| Build | A static person directory: three technicians with capability `repair-cooling`, limited by hall, and two capacity owners with capability `approve-drain`, limited by the number of racks. The `cooling_failed` branch gives a technician a task, with escalation to a lead. The governance console, to answer the tasks |
| Docs | Guides: People and tasks. Operate: Console, Governance |
| Code | `inbox/HumanTask.java`, `inbox/Inboxes.java`, `participant/StaticPersonDirectory.java` |
| Done when | A technician's task appears in the console and completing it moves the workflow on. Leaving it past its timeout escalates it |

### Phase 7: Cap the power, drain the rack

| | |
| --- | --- |
| Build | `PowerUnit`, a third `RobotType`, with capability `cap-power`. The `cooling_failed` branch becomes two parallel paths: the technician task, and a power cap on the rack's PDU followed by a wait for `rack-normal`. If that wait times out: an `approve-drain` task for a capacity owner, then an `external` node that asks the simulated job scheduler to drain the rack. The power cap has a compensating step that lifts it |
| Docs | Guides: Triggers and events (the "Hand work to an outside system" section). Concepts: Workflows (parallel, join, compensation) |
| Code | `workflow/ExternalTaskHandler.java`, the returns desk's `Carrier.java`, the parallel, join and compensation handling in `WorkflowEntity.java` |
| Done when | Both paths run at once and the workflow joins them. A rejected drain leaves the rack capped and ends with that outcome. The scheduler, sent the same task id twice, drains once |

### Phase 8: Stop a node

| | |
| --- | --- |
| Build | `--cluster N` and `--manual` options and a `run-datacenter.sh` script. Viewer scenarios: take a cooling unit offline, make a cooling unit fault, make an inspection robot fault, heat a whole row |
| Docs | Operate: Clustering, Dev viewer, Observability. Concepts: Replay |
| Code | `viewer/DemoControls.java`, `viewer/DemoNode.java`, the cluster configuration in the returns desk's `Main.nodeConfig` |
| Done when | With three nodes, stopping the node that holds a workflow waiting for `rack-normal` moves it to another node, it still ends when the event arrives, and the cooling unit received the fan-speed command once |

### Phase 9: Decide what to publish

Not built until we decide. The options are a docs page for the example, a line in the README, or keeping it as a learning module only.

## Left out on purpose

- Plan nodes and MCP: the returns desk covers both.
- gRPC tools and real model providers.
- Real device and facility protocols such as Redfish, SNMP, Modbus or BACnet. The simulated connectors stand where they would go.
- A real job scheduler such as Slurm or Kubernetes. The simulated one stands where it would go.

## Docs findings

Add a row whenever the docs and the code disagree, or the docs leave out something we needed.

| Date | Page | Finding | Status |
| --- | --- | --- | --- |
| 2026-12-30 | Concepts: Participants; Reference: Graph spec | `assignTo.when` can read `participant.id`, `participant.kind` and `participant.location` (`Assigner.pick`). The docs mention only `input` and `limits` | Open |
