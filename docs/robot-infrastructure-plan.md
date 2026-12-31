# Robot infrastructure

Status: all four phases built on 2026-12-31, with one gap: the ROS 2 adapter is tested with stand-ins for `rclpy` and has not been run against ROS 2 or a simulated Nav2, so that part of phase 2's "done when" is open. The choices in "Decisions to confirm" are still open for review. Decisions taken on 2026-12-31: gRPC first and VDA 5050 second; the first client library is Python with a ROS 2 adapter, then Rust. Code and settings marked **new** did not exist before this plan.

A team that builds robots should be able to connect one to Kin by installing a client library on the robot and adding one module on the server. Before this plan they got two Java interfaces (`RobotType`, `FleetConnector`) and a simulator, and had to write the transport, the reconnect logic and the liveness check themselves.

## What exists

`kin-core` has `RobotEntity` (one per robot, sharded), `RobotType`, `FleetConnector` and `SimulatedFleet`. A task is recorded as accepted, then sent, and done only when the robot reports it. Commands carry an idempotency key. A repeated report is ignored. Position reports are never journaled.

## What is missing

| Gap | Before this plan | Phase |
| --- | --- | --- |
| Wire protocol | `FleetConnector` is a Java interface; the only implementation is `SimulatedFleet` | 1 |
| Robots added at run time | `connector.robots()` is read once at startup | 1 |
| Liveness | A robot is offline only when the connector says so; silence is not noticed | 1 |
| Robot identity | No token; any caller of the connector can report as any robot | 1 |
| A send that fails while the robot counts as online | The task stays unsent until the workflow step times out | 1 |
| Task updates as their own message | A task update must be dug out of a report by `RobotType.taskUpdate` | 1 |
| Client library | Nothing runs on the robot | 2 |
| Reconnect merge | A robot cannot say which tasks it still holds, or what finished while it was offline | 2 |
| Progress | `PROGRESS` writes an activity line; its detail reaches neither the journal nor the workflow | 3 |
| Queue | One task per robot; with every robot busy the task goes to a role inbox | 3 |
| `PAUSE` | `RobotCommand.Kind.PAUSE` is declared and never sent | 3 |
| Test kit | `SimulatedFleet` always reports "shelved" and does not speak a real protocol | 3 |
| Fleet managers | No VDA 5050 or Open-RMF connector | 4 |

## What it looks like

### On the server

```java
RobotGateway gateway = RobotGateway.create(RobotAuthenticator.tokens(tokensByRobotId));   // new
RobotType<JsonNode, JsonNode> amr = GatewayFleets.json("amr");                            // new
Kin kin = Kin.on(Postgres.at(url, user, password))
        .fleet(amr, gateway.connector(amr))                                               // new
        .start();
gateway.attach(kin);
Server server = ServerBuilder.forPort(7443)
        .useTransportSecurity(certChain, privateKey)
        .addService(gateway.service())
        .build().start();
```

No robot is listed. A robot is enrolled when it first connects with a token the authenticator accepts.

### On the robot (phase 2)

```python
from kin_robot import Robot

robot = Robot("amr-12", fleet="amr", url="kin.example.com:7443", token=TOKEN,
              capabilities=["move", "inspect-rack"], location="hall-1")

@robot.task("inspect-rack")
async def inspect(task):
    await task.progress({"stage": "driving"})
    reading = await scan(task.input["rack"])
    return {"temperature": reading}

robot.run()
```

The library reconnects, sends heartbeats, keeps finished results on disk until the server has recorded them, and runs a task once for one idempotency key.

## The protocol

`kin/robot-gateway/src/main/proto/kin/robot/v1/robot_link.proto` (**new**), one two-way stream per robot: `RobotLink.Connect`. The token travels in the `authorization` metadata.

| From the robot | Meaning |
| --- | --- |
| `Hello` | Robot id, fleet (the `RobotType` name), capabilities, location, the tasks it holds, whether it is paused. First message |
| `Report` | Current state as JSON. Not journaled |
| `TaskUpdate` | Progress, milestone, done, failed or fault for one task, with an update id. Sent again until acknowledged |
| `CommandAck` | The robot has the command and will act on it once |
| `Heartbeat` | Still here |

| From the server | Meaning |
| --- | --- |
| `Welcome` | Heartbeat interval |
| `Command` | Assign, cancel, pause or resume, with the idempotency key |
| `UpdateAck` | The update is in the journal; the robot can drop it |

Rules:

- The server acknowledges a `TaskUpdate` only after the robot's entity has recorded it. A robot that loses the link sends the update again; the entity ignores one it already recorded.
- A command counts as sent only when the robot acknowledges it.
- A robot can connect to any node. A command from the node that runs the robot's entity reaches the node that holds the robot's stream through cluster pub/sub.
- The entity sends tasks, never motor commands. Motion control and emergency stop stay on the robot.

## Phases

### Phase 1: protocol, gateway, liveness and enrolment

| | |
| --- | --- |
| Core | `Robots.enrol(type, info)` and `Robots.retire(id)`. `RobotEntity` records its type (`Enrolled` event, **new**). `FleetConnector.Listener.onTaskUpdate` and `onHeartbeat` (**new**). `FleetConnector.silenceLimit()` and `kin.robot-silence-limit` (**new**): an online robot that sends nothing for that long goes offline. `kin.robot-send-retry-interval` (**new**): a send that fails while the robot counts as online is tried again, and the task fails with `ROBOT_OFFLINE` after `robot-offline-queue-limit` |
| Module | `kin-robot-gateway` (**new**): the proto, `RobotGateway`, `RobotAuthenticator`, `GatewayFleets.json` |
| Tests | `RobotTest` (enrol, retire, silence, send retry, recorded-then-acknowledged updates), `RobotGatewayTest` (a protocol client over in-process gRPC), `RobotGatewayClusterTest` (two nodes) |
| Docs | Guides: Robots. Reference: Modules, Configuration, Limits, Failure kinds |
| Done when | A robot that connects with a valid token is enrolled and gets a task from a `task` node. The step ends only after its done update, and the acknowledgement follows the journal write. A wrong token is refused. A robot that stops sending heartbeats goes offline. A robot connected to node B gets a task whose entity runs on node A |

### Phase 2: the Python client and ROS 2

| | |
| --- | --- |
| Build | `clients/python/kin_robot` (**new**), generated from the same proto: reconnect with backoff, heartbeats, an on-disk outbox for task updates, one run per idempotency key kept across restarts, task handlers. `kin_robot.ros2`: maps a Kin task to a ROS 2 action (the example uses Nav2 `NavigateToPose`), forwards action feedback as progress and a topic as reports. `clients/README.md` (**new**) is the behaviour every client follows and the scenario list (S1 to S9) each is tested with |
| Core | Reconnect merge: `Hello` lists the tasks the robot holds (`FleetConnector.Listener.onConnected`, **new**); the entity sends again a task the robot lost, and cancels one the robot holds that the entity has closed |
| Done when | Killing the robot process mid-task and starting it again finishes the task once. Cutting the link while a task finishes delivers the result after reconnect. The ROS 2 example runs against a simulated Nav2 |

### Phase 2b: a Rust client

Added on 2026-12-31. ROS 2 teams mostly write C++ and Python, so Python comes first. A Rust client suits robots that should run one static binary with no interpreter.

| | |
| --- | --- |
| Build | `clients/rust/kin-robot` (**new**), generated from the same proto with `tonic`: the same reconnect, heartbeat, outbox and one-run-per-key behaviour as the Python client, checked by the same scenario list |
| Done when | The phase 2 kill and link-cut checks pass with the Rust client |

### Phase 3: what fleets need from the core

| | |
| --- | --- |
| Build | Journaled progress milestones that a workflow can read: `TaskUpdate.Status.MILESTONE`, kept by the robot's entity (the last 20 of a task) and handed to the workflow as `milestones` in the step's result. A `task` node option to wait for the next free participant: `assignTo.waitForFree`, with `kin.task-wait-interval`. `PAUSE` and `RESUME` sent through the entity: `Robots.pause` and `Robots.resume`, called by governance's `pauseRobot` and `resumeRobot`. A test kit, `kin-robot-testkit` (**new**): `TestRobot`, a scriptable robot that speaks the real protocol, `InProcessGateway`, and `RobotDevServer` for client libraries |
| Done when | `TaskNodeTest`, `DirectoryTest` and `RobotTest` hold for all three kinds of participant with the new option |

### Phase 4: fleet managers

| | |
| --- | --- |
| Build | `kin-vda5050` (**new**): `Vda5050Connector`, a `FleetConnector` that sends orders and instant actions and reads state and connection messages over MQTT (`MqttLink`, with `PahoMqttLink` on Eclipse Paho), and `SimulatedAgv`. An Open-RMF connector is decided after it |
| Done when | A VDA 5050 simulator takes an order from a `task` node and its state closes the step |

## Decisions to confirm

| Decision | Taken | Alternative |
| --- | --- | --- |
| A robot enrols itself on first connect | Yes, when the authenticator accepts its token | An operator enrols each robot first |
| A retired robot that connects again | Refused until an operator enrols it again | Enrolled again by its token |
| Default of `kin.robot-silence-limit` | Off; the gateway sets three heartbeat intervals for its own fleets | On for every connector |
| TLS | The application adds `gateway.service()` to its own gRPC server and configures TLS there | The gateway owns the server |
| Robot tokens | `RobotAuthenticator` is an interface; `tokens(map)` compares in constant time | mTLS client certificates |
| A task that was running when the robot process stopped | The client runs the handler again, with a flag on the task; the application can choose `FAULT` instead | `FAULT` by default, so another robot takes it |
| Milestones | Kept by the robot's entity and handed over in the step's result | Also journaled by the workflow while the step runs |
| Waiting for a free participant | The workflow asks again every `kin.task-wait-interval` | The directory tells waiting steps when presence changes |
| A pause and the step's `timeout` | The timeout keeps running | The pause stops the clock |
| VDA 5050: when an order counts as sent | When the AGV's state shows its `orderId` | When the broker takes the message |

## Limits that stay

- One task per robot at a time. Phase 3 added waiting on the workflow's side, not a queue on the robot.
- No Open-RMF connector.
- The client libraries are not on PyPI or crates.io.
- The silence check runs inside the robot's entity. An entity that has been passivated checks again when it next receives a message.
- Every node must register the same fleets, as with agents and tools.
