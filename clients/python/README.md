# kin-robot (Python)

The library that runs on a robot and connects it to a Kin runtime's `RobotGateway`. A Kin workflow `task` node asks for a capability; the runtime picks a robot; this library receives the task, runs your handler and reports the result.

It follows the rules in [`../README.md`](../README.md) and speaks the protocol in `kin/robot-gateway/src/main/proto/kin/robot/v1/robot_link.proto`.

- Python 3.10 or later. Uses `asyncio` and `grpc.aio`.
- Dependencies: `grpcio` and `protobuf`. State is kept with the standard library's `sqlite3`.
- Version `0.1.0`. Not on PyPI.
- `kin_robot.ros2` is an adapter for ROS 2 actions and topics. It is tested with fakes only and has not been run against ROS 2 or Nav2. See [ROS 2](#ros-2).

## Install

From this directory:

```sh
pip install .
```

To work on the library:

```sh
uv sync            # creates .venv with the test tools
uv run pytest
```

## Example

```python
from kin_robot import Robot, TaskFailed

robot = Robot("amr-12", fleet="amr", url="kin.example.com:7443", token=TOKEN,
              capabilities=["move"], location="hall-1", state_dir="/var/lib/kin-robot",
              tls=True)

@robot.task("inspect-rack")                     # registers the handler and adds the capability
async def inspect(task):
    # task.id, task.capability, task.input (dict), task.restarted (bool)
    await task.progress({"percent": 40})        # sent once if the link is up, dropped otherwise
    await task.milestone({"stage": "at-rack"})  # kept on disk until the server acknowledges it
    await task.wait_if_paused()
    return {"temperature": 41}                  # DONE

@robot.on_pause
async def hold(): ...

@robot.on_resume
async def go(): ...

robot.report({"battery": 80})                   # the robot's current state
robot.run()                                     # blocks
```

`examples/simple_robot.py` is a robot you can run against the development server; the commands are at the top of the file.

## Handlers

`@robot.task(capability)` registers one handler for a capability. The handler takes the task and its outcome becomes the task's final update:

| The handler | Update sent | What the workflow does |
| --- | --- | --- |
| returns a value | `DONE`, the value as JSON | The value is the step's result. `None` sends no detail. |
| raises `TaskFailed(detail)` | `FAILED` | The step fails for good: no robot can do this. A string `detail` is sent as `{"error": detail}`. |
| raises any other error | `FAULT`, `{"error": "<Type>: <message>"}` | The step's retry may give the task to another robot. |
| returns a value that is not JSON | `FAULT` | As above. |

A task with no handler for its capability gets `FAULT`.

An `async def` handler runs on the event loop and gets a `Task`:

| | |
| --- | --- |
| `task.id` | The server's task id. |
| `task.key` | The idempotency key of the `ASSIGN` command. |
| `task.capability`, `task.input` | The capability asked for and the input parsed from JSON (`{}` when there is none). |
| `task.restarted` | `True` when the handler started before for this task and the process stopped before it finished. |
| `await task.progress(detail)` | Sends `PROGRESS` once if the link is up. Returns `False` if it was dropped. |
| `await task.milestone(detail)` | Writes `MILESTONE` to the outbox, then sends it. Returns once it is on disk. |
| `await task.wait_if_paused()` | Returns at once when not paused; otherwise waits for `RESUME`. |
| `task.paused`, `task.cancelled` | The pause state; whether the server cancelled the task. |

A plain function (not `async def`) runs in a thread and gets a `BlockingTask`: the same names, but `progress`, `milestone` and `wait_if_paused` block instead of being awaited.

**Limit: a plain handler cannot be stopped.** When the server cancels its task the thread keeps running; its result is thrown away and nothing is sent. Read `task.cancelled` in long loops and return. Python also waits for such a thread before the process exits.

Do not block the event loop in an `async def` handler: heartbeats are sent from the same loop, and the server counts a robot offline after three missed heartbeat intervals.

### Cancel

On `CANCEL` the library cancels the handler's asyncio task (the handler sees `asyncio.CancelledError` at its next `await`), marks the task cancelled on disk and deletes every update it still holds for the task. It sends no update. The same `ASSIGN` arriving again is acknowledged and not run.

### Pause and resume

On `PAUSE` and `RESUME` the library writes the pause state to disk, then calls the `@robot.on_pause` or `@robot.on_resume` callbacks. A callback runs once per change: a command the server sends again is acknowledged and nothing else happens. Callbacks may be `async def` or plain functions (run in a thread).

The library does not stop a handler on `PAUSE`. The handler decides where it is safe to hold, with `await task.wait_if_paused()` or `task.paused`.

The pause state is read from disk at the start and sent in `Hello`, so the server sends `RESUME` if the pause ended while the robot was away. The callbacks are not called for the state found at the start; read `robot.paused`.

## Reports

`robot.report(state)` sets the robot's current state, a dict. The library sends the latest one as a `Report` if the link is up, and sends it again after each reconnect. It may be called from any thread, and before `run()`.

Reports are not written to disk and are not acknowledged. After a process restart nothing is sent until the application calls `report` again.

## Options

`Robot(robot_id, *, fleet, url, state_dir, ...)`

| Option | Default | Meaning |
| --- | --- | --- |
| `robot_id` | required | Stable for the life of the machine. Sent as `Hello.robot_id`. |
| `fleet` | required | The robot type's name on the server. |
| `url` | required | `host:port` of the `RobotGateway`. |
| `state_dir` | required | The directory for the state file. See [What is on disk](#what-is-on-disk). |
| `token` | `None` | Sent as `authorization: Bearer <token>` metadata. With `None` no metadata is sent. |
| `capabilities` | `()` | Capabilities to announce besides those of the registered handlers. |
| `location` | `""` | A site, hall or zone, sent as `Hello.location`. |
| `tls` | `True` | `False` connects in plain text, which is what the development server speaks. |
| `root_certificates` | `None` | PEM bytes, or a path to a PEM file, for `tls=True`. `None` uses gRPC's default roots. |
| `on_restart` | `"rerun"` | What to do with a task that was running when the process stopped: `"rerun"` runs the handler again with `task.restarted` set; `"fault"` sends `FAULT` and does not run it. |
| `reconnect_min` | `0.5` | Seconds to wait before the first reconnect. |
| `reconnect_max` | `30.0` | The wait doubles after each failed attempt up to this many seconds. |
| `resend_interval` | `5.0` | Seconds between sends of the updates the server has not acknowledged. |
| `channel_options` | `None` | gRPC channel options, passed to `grpc.aio` as they are. |

**Limit: `tls=True` and `root_certificates` are not covered by a test.** The development server is plain text only, so every test connects with `tls=False`.

Running:

- `robot.run()` blocks and runs its own event loop. SIGINT and SIGTERM stop it.
- `await robot.serve()` does the same inside a running loop.
- `await robot.stop()` ends the stream and cancels the running handlers. Nothing is recorded for a handler cancelled this way: its task stays marked as running on disk and `on_restart` applies at the next start.
- `robot.connected` is `True` between a `Welcome` and the end of that stream. `robot.paused` is the pause state.

The library logs to the `kin_robot` logger.

## Errors

| Error | When |
| --- | --- |
| `AuthenticationError` | The server answered `UNAUTHENTICATED`: it refused the token. |
| `RobotRetired` | The server answered `PERMISSION_DENIED`: the robot is retired. |
| `FleetNotFound` | The server answered `NOT_FOUND`: it has no fleet with this name. |
| `StateDirLocked` | Another process uses the same robot id and state directory. |

The first three are subclasses of `ConnectionRefused` (with `.code` and `.details`). `run()` and `serve()` raise them and the library does not connect again. Every other end of the stream is followed by a reconnect.

**Limit: a retired robot is refused when it connects, not before.** The development server leaves the open stream of a robot it retires as it is: it sends `CANCEL` for the robot's task and nothing else. `RobotRetired` is raised at the next connect.

## How it behaves

### Connecting

The library opens `RobotLink.Connect`, sends `Hello` and waits for `Welcome`. `Hello.held_task_ids` lists every task that is running or whose final update is not acknowledged. After `Welcome` it sends everything in the outbox, then the latest report, and a `Heartbeat` every `Welcome.heartbeat_interval_ms`.

When the stream ends it connects again after `reconnect_min` seconds. The wait doubles after each failed attempt up to `reconnect_max`, and goes back to `reconnect_min` after a `Welcome`. Each wait is changed by a random factor between 0.8 and 1.2.

Handlers keep running while the link is down.

**Limit: a link that dies without closing is found only by gRPC or TCP.** The protocol has no message from the server that the robot could miss, so the library does not time a silent link out. gRPC keepalive can be set through `channel_options`; this is not covered by a test, and the server must allow the ping interval.

**Limit: one process per robot id.** When the same robot id connects twice, the server ends the older stream with `ABORTED`, and that client connects again. Two processes with one id take the stream from each other without end. The lock on the state directory stops this on one machine only.

### Tasks and idempotency keys

On `ASSIGN` with a key it has not seen, the library writes the task to disk, acknowledges the command and starts the handler. One key is run once:

- the key is running: the command is acknowledged and nothing else happens;
- the key has finished: the recorded final update is sent again, with the same `update_id`;
- the key was cancelled: the command is acknowledged and nothing else happens.

A command is acknowledged after it is handled. If writing to disk fails, there is no acknowledgement and the server sends the command again.

When a new attempt of a task arrives (the same task id under a new key), an update of an earlier attempt that is still in the outbox is deleted. `TaskUpdate` carries the task id and not the attempt, so the server could not tell the old update from a new one.

### The outbox

`MILESTONE`, `DONE`, `FAILED` and `FAULT` are written to the outbox on disk before they are sent. The final update and the task's change to "finished" are one SQLite transaction. An update is sent when it is made if the link is up, again after every `Welcome`, and again every `resend_interval` seconds. It is deleted on `UpdateAck`.

`PROGRESS` is never written to disk.

### Restart

At the start the library reads the tasks that were running when the process stopped:

- `on_restart="rerun"`: each handler is started again before the first connect, with `task.restarted` set. The handler decides what to repeat.
- `on_restart="fault"`: each task gets `FAULT` and its handler is not run.

A task whose handler had finished is not run again: its final update is in the outbox and is sent after the reconnect.

**Limit: milestones of a run that is repeated are sent again.** The server takes a milestone equal to the one before it as a repeat; any other milestone from the second run is added to the task's milestones.

## What is on disk

One SQLite file, `<state_dir>/kin-robot-<robot_id>.db`, and a lock file beside it, `kin-robot-<robot_id>.db.lock`. Characters of the robot id other than letters, digits, `.`, `_` and `-` become `_` in the file name.

| Table | Holds |
| --- | --- |
| `tasks` | One row per idempotency key: task id, capability, input, state (`running`, `finished`, `cancelled`), how many times the handler started, and the final update. |
| `outbox` | The updates the server has not acknowledged. |
| `kv` | The pause state. |

Running tasks are always kept. Of the tasks that are over, the newest 200 are kept, plus any whose update is still in the outbox. An `ASSIGN` for a key older than that would be run again.

Task input and results are stored as the server sent them and as the handler returned them. The token is not written to disk.

Every write is committed with `synchronous=FULL` before the library goes on. The tests kill the process with SIGKILL; none of them cuts the power.

**Limit: writes run on the event loop.** A slow disk delays heartbeats by the time a commit takes.

## ROS 2

`kin_robot.ros2` maps a Kin task to a ROS 2 action and a topic to reports. `rclpy` is imported only when the bridge builds an `ActionClient`, so `import kin_robot` and `import kin_robot.ros2` work without ROS 2.

**The adapter is tested with fakes only.** `tests/test_ros2.py` uses small stand-ins for the `rclpy` calls the adapter makes (`ActionClient.wait_for_server`, `send_goal_async`, the goal handle's `accepted`, `get_result_async`, `cancel_goal_async`, the result's `status` and `result`, and `Node.create_subscription`). It has not been run against ROS 2 or Nav2, and `examples/nav2_robot.py` has not been run at all.

```python
from kin_robot.ros2 import Ros2Bridge

bridge = Ros2Bridge(node, robot)
bridge.action("move", NavigateToPose, "navigate_to_pose",
              goal=to_goal,                     # fn(task.input) -> Goal
              result=lambda r: {"arrived": True},   # fn(result) -> dict; optional
              feedback=to_progress,             # fn(feedback) -> dict or None; optional
              feedback_as="progress")           # or "milestone"
bridge.report_topic("/amcl_pose", PoseWithCovarianceStamped, to_report, min_interval=1.0)

threading.Thread(target=rclpy.spin, args=(node,), daemon=True).start()
robot.run()
```

`bridge.action(...)` registers a task handler for the capability. For each task it waits for the action server, sends one goal and waits for its result:

| What happens | Task outcome |
| --- | --- |
| The goal ends `SUCCEEDED` | `DONE` with `result(result_msg)`, or `{}` without a `result` function |
| The action server is not there within `server_timeout` seconds (default 10) | `FAULT` |
| The goal is rejected | `FAULT` |
| The goal ends `ABORTED` or `CANCELED` | `FAULT` |
| The `result` function raises `TaskFailed` | `FAILED` |
| The Kin task is cancelled, or the robot stops | `cancel_goal_async()` is called; no update is sent. The handler does not wait for the action server's answer. |

Each feedback message goes through `feedback`; a dict is forwarded as `PROGRESS` or, with `feedback_as="milestone"`, as `MILESTONE`. `None` skips the message.

`bridge.report_topic(topic, msg_type, fn, min_interval=1.0, qos=10)` subscribes to the topic and passes `fn(msg)` to `robot.report`, at most once every `min_interval` seconds. Messages in between are dropped.

`rclpy` runs its callbacks on the thread that spins the node; the Kin client runs on an asyncio loop. The bridge moves each `rclpy` future's result to the loop with `add_done_callback` and `loop.call_soon_threadsafe`. The `feedback` function and the function given to `report_topic` are called on the `rclpy` thread. The application spins the node itself.

The bridge does nothing on `PAUSE`: it does not cancel or hold the goal. Use `@robot.on_pause` for that.

## Tests

```sh
uv run pytest
```

- `tests/test_store.py`: the state file.
- `tests/test_robot.py`: the client's rules against a scripted `RobotLink` server in the same process.
- `tests/test_ros2.py`: the ROS 2 adapter against fakes.
- `tests/e2e/test_scenarios.py`: scenarios S1 to S9 of `../README.md` against `kin-robot-dev-server`. They are skipped, with the reason, when the server is not installed. Install it from the repository root with `./gradlew :kin-robot-testkit:installDist`. It needs Java 21; the tests set `JAVA_HOME` to the Homebrew path when it is not set.

## Generated code

`kin_robot/_proto/` is generated from the repository's `robot_link.proto` and committed. After the proto changes:

```sh
uv sync
scripts/gen_proto.sh
```

The script uses `grpcio-tools` 1.86.1. The generated code needs `grpcio` 1.86.1 or later and `protobuf` 7.35.1 or later, which is what `pyproject.toml` asks for.
