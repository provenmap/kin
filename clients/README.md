# Robot client libraries

Libraries that run on the robot and speak the `RobotLink` protocol to a Kin runtime's `RobotGateway`.

| Directory | Language | Package |
| --- | --- | --- |
| `python/` | Python 3.10+ | `kin_robot`, with a ROS 2 adapter in `kin_robot.ros2` |
| `rust/kin-robot/` | Rust | `kin-robot` |

The contract is `kin/robot-gateway/src/main/proto/kin/robot/v1/robot_link.proto`. Both libraries are generated from it and follow the rules below. Neither is published to a package index yet.

## What a client library does

1. **Connect.** Opens `RobotLink.Connect` with `authorization: Bearer <token>` metadata, sends `Hello` and waits for `Welcome`. `Hello.held_task_ids` lists every task that is running or has a final update the server has not acknowledged. `Hello.paused` is the robot's pause state.
2. **Stay connected.** Sends `Heartbeat` every `Welcome.heartbeat_interval_ms`. When the stream ends it connects again, waiting 0.5 s at first and doubling up to 30 s, with jitter; the wait starts again from 0.5 s after a `Welcome`. It stops for good on `UNAUTHENTICATED`, `PERMISSION_DENIED` (the robot is retired) and `NOT_FOUND` (no such fleet), and reports the error to the application.
3. **Acknowledge every command** with `CommandAck`, including one it has seen before.
4. **Run a task once for one idempotency key.** On `ASSIGN` with a new key it writes the task to disk, acknowledges, and runs the handler registered for the capability. On a key it has seen: if the task is running it does nothing more; if it finished it sends the recorded final update again. With no handler for the capability it sends `FAULT`.
5. **Keep updates until acknowledged.** `MILESTONE`, `DONE`, `FAILED` and `FAULT` are written to an outbox on disk before they are sent, sent again after every reconnect and every few seconds, and removed on `UpdateAck`. `PROGRESS` is sent once if the link is up and dropped otherwise.
6. **Map the handler's outcome.** A returned value is `DONE` with that value as `detail_json`. The library's "task failed" error is `FAILED` (no robot can do it). Any other error is `FAULT` (this robot cannot; another may).
7. **Cancel.** On `CANCEL` it stops the handler if the task is running, forgets the task and drops any update it still holds for it. No update is sent.
8. **Pause and resume.** On `PAUSE` and `RESUME` it stores the pause state on disk and calls the application's callbacks. A handler can read the state and wait for the resume.
9. **Restart.** A task that was running when the process stopped is run again by default, with a flag on the task that says so. The application can choose to send `FAULT` for it instead.
10. **Reports.** The application sets the robot's current state; the library sends the latest one as a `Report`, and sends it again after each reconnect.

The state directory holds the tasks by idempotency key (the last 200 finished ones are kept), the outbox and the pause state.

## Scenarios

Each library has an end-to-end test for every row, run against `kin-robot-dev-server` (`./gradlew :kin-robot-testkit:installDist`, then `kin/robot-testkit/build/install/kin-robot-dev-server/bin/kin-robot-dev-server --port 0`; see `RobotDevServer` for its commands).

| # | Scenario | Passes when |
| --- | --- | --- |
| S1 | A task is assigned and the handler returns | The server prints `finished <instance> COMPLETED` with the handler's value under `data` |
| S2 | The handler reports progress and two milestones | The result has both milestones under `milestones`, in order |
| S3 | The robot process is killed while the handler runs, then started again | The workflow completes once; the task carries the restart flag on its second run |
| S4 | The link is cut while the handler runs, the handler finishes, the link comes back | The result arrives after the reconnect; the handler ran once |
| S5 | The link is cut, the handler finishes, the process is killed, the link comes back, the process starts again | The result arrives from the outbox on disk; the handler is not run again |
| S6 | The server pauses and resumes the robot | The pause callback runs, `robots` shows `paused=true`; then the resume callback runs |
| S7 | The token is wrong | The client stops with an authentication error and does not connect again |
| S8 | The handler raises an ordinary error on robot A while robot B is free | A sends `FAULT`; the task completes on B |
| S9 | The robot is retired while its handler runs | The handler is cancelled and no update is sent for the task |

S4 and S5 cut the link with a TCP proxy between the client and the server that the test can stop and start.
