# kin-robot (Rust)

The library that runs on a robot and connects it to a Kin runtime's `RobotGateway`. It builds into the robot's own binary; no interpreter is needed on the robot.

It speaks the `RobotLink` protocol (`kin/robot-gateway/src/main/proto/kin/robot/v1/robot_link.proto`) and follows the ten rules in [`clients/README.md`](../../README.md). The library is at version `0.1.0`, and the protocol may still change before its first stable release.

## Add it to a robot

The crate is not on crates.io. `build.rs` generates the gRPC client from the proto file in the repository, at `../../../kin/robot-gateway/src/main/proto`, so the crate builds only from a checkout of the Kin repository. Depend on it by path:

```toml
[dependencies]
kin-robot = { path = "/path/to/kin/clients/rust/kin-robot" }
serde_json = "1"
tokio = { version = "1", features = ["rt-multi-thread", "macros"] }
```

No `protoc` is needed on the machine; the build brings its own (`protoc-bin-vendored`). TLS uses rustls with the `ring` provider, which needs a C compiler at build time.

The library runs on a Tokio runtime. `Robot::run` and every handler must be called inside one.

## Example

```rust
use kin_robot::{Robot, Task, TaskError};
use serde_json::{json, Value};

#[tokio::main]
async fn main() -> Result<(), kin_robot::Error> {
    let token = std::env::var("KIN_ROBOT_TOKEN").expect("KIN_ROBOT_TOKEN");
    let robot = Robot::builder("amr-12", "amr", "https://kin.example.com:7443")
        .token(token)
        .capability("move")
        .location("hall-1")
        .state_dir("/var/lib/kin-robot")
        .on_restart(kin_robot::OnRestart::Rerun)
        .task("inspect-rack", |task: Task| async move {
            task.progress(json!({"percent": 40})).await;
            task.milestone(json!({"stage": "at-rack"})).await;
            task.wait_if_paused().await;
            Ok::<Value, TaskError>(json!({"temperature": 41}))
        })
        .on_pause(|| async { /* hold */ })
        .on_resume(|| async { /* go on */ })
        .build()?;

    let handle = robot.handle();
    handle.report(json!({"battery": 80}));
    robot.run().await
}
```

`examples/simple_robot.rs` is a robot for the development server. From the repository root:

```sh
./gradlew :kin-robot-testkit:installDist
kin/robot-testkit/build/install/kin-robot-dev-server/bin/kin-robot-dev-server --port 7443
```

Then, in `clients/rust/kin-robot`, run `cargo run --example simple_robot` and type `task inspect-rack {"rack":"R-7"}` into the server's terminal. The server prints `finished dev-inspect-rack-1 COMPLETED` with the handler's value under `data`.

## Options

`Robot::builder(robot_id, fleet, endpoint)` takes the robot's id, the fleet name registered on the server, and the server's address. The address is `https://host:port`, or `http://host:port` for a plain-text server such as `kin-robot-dev-server`. `build()` returns `Error::Config` for an address with any other scheme.

| Option | What it does | Default |
| --- | --- | --- |
| `token(t)` | Sent as `authorization: Bearer <t>`. | None; only a server that takes any robot accepts that. |
| `state_dir(path)` | The directory for `state.json`. Required: `build()` returns `Error::Config` without it. | |
| `task(capability, handler)` | Registers the handler and adds the capability to `Hello.capabilities`. | |
| `capability(name)` | Adds a capability with no handler. A task for it is answered with `FAULT`. | |
| `location(name)` | `Hello.location`: a site, hall or zone the server's assignment rules can read. | Empty |
| `on_restart(OnRestart)` | `Rerun` or `Fault`; see [Restart](#restart). | `Rerun` |
| `on_pause(f)`, `on_resume(f)` | Called when a `PAUSE` or `RESUME` changes the stored pause state. | None |
| `resend_interval(d)` | How often unacknowledged updates are sent again while the link is up. | 3 s |
| `connect_timeout(d)` | The longest wait for the TCP connection, and then for `Welcome`. | 10 s |
| `ca_certificate(pem)` | Trusts this certificate in place of the built-in web roots. `https://` only. | Web roots (`webpki-roots`) |
| `tls_domain(name)` | The name to check the server's certificate against. `https://` only. | The endpoint's host |
| `http2_keep_alive(d)` | Sends an HTTP/2 ping this often; the connection is dropped when no answer comes in 20 s. | Off |

`build()` checks the options and opens the state directory. Nothing connects until `run()`.

## Handlers

A handler is an async function from a `Task` to `Result<serde_json::Value, E>`, where `E` converts into `TaskError`.

| The handler | The update | What the workflow does |
| --- | --- | --- |
| returns `Ok(value)` | `DONE` with `value` | The step's result has `value` under `data`. |
| returns `Err(TaskError::failed(detail))` | `FAILED` | The step fails; no robot is tried again. |
| returns any other `Err`, or panics | `FAULT` | The step's retry may give the task to another robot. |

Any `std::error::Error` converts into a `FAULT` with `?`; its message is sent as `{"error": "..."}`. `TaskError::fault(detail)` makes one with your own detail. `TaskError` does not implement `std::error::Error` itself, and `Box<dyn Error>` and `anyhow::Error` do not convert: map those with `TaskError::fault(e.to_string())`.

A `Task` gives the handler:

- `id()`, `capability()`, `input()` (an `ASSIGN` with no input gives `{}`), `idempotency_key()`.
- `restarted()`: true when this run follows a process restart.
- `progress(value)`: sends `PROGRESS` once if the link is up. With the link down it is dropped.
- `milestone(value)`: written to disk, then sent, and sent again until acknowledged. The server keeps the last 20 of a task and gives them to the workflow under `milestones`. It takes a milestone equal to the task's last one as a repeat, so two equal milestones in a row are recorded once.
- `is_paused()` and `wait_if_paused()`: the second returns at once when the robot is not paused, and otherwise waits for `RESUME`.
- `is_cancelled()` and `cancelled()`: see [Cancel](#cancel).

The handler runs once for one idempotency key. The server sends an `ASSIGN` again when it gets no acknowledgement; the library acknowledges it again and does not start a second run. If the task has finished, it sends the recorded final update again.

A handler that never returns holds its task until the server cancels it. The library sets no time limit on handlers.

## What is on disk

The state directory holds one file, `state.json`:

- **The tasks, by idempotency key**: each task's id, capability, input and state (`running`, `finished` or `cancelled`), and for a finished one its final update. The last 200 finished and cancelled tasks are kept; an older one is dropped only after its final update is acknowledged.
- **The outbox**: the `MILESTONE`, `DONE`, `FAILED` and `FAULT` updates the server has not acknowledged.
- **The pause state**, and the keys of the last 32 `PAUSE` and `RESUME` commands.

Every change is written to `state.json.tmp`, synced, and renamed over `state.json`, so the file is always one whole state. A task is on disk before its `ASSIGN` is acknowledged, and an update is on disk before it is sent. If a write fails, the change is not applied: an `ASSIGN` is left unacknowledged so the server sends it again, a milestone is dropped, and a handler's result is tried again every second.

Task inputs and results are in this file as plain JSON. Protect the directory as you would the data.

Limits:

- One state directory belongs to one robot process. Two processes on one directory overwrite each other's state; the library does not lock the directory.
- `build()` returns `Error::Store` for a `state.json` it cannot read. It does not repair or replace the file.
- The whole file is rewritten on each change. It holds at most 200 ended tasks with their inputs and results.

## Connection

`run()` opens the stream, sends `Hello` and waits for `Welcome`. `Hello.held_task_ids` lists every running task and every task with a final update in the outbox. It then sends a `Heartbeat` every `Welcome.heartbeat_interval_ms`.

When the stream ends, the library connects again. It waits 0.5 s the first time and doubles the wait up to 30 s; each wait is changed by up to a fifth either way. After a `Welcome` the wait starts again from 0.5 s. Handlers keep running while the link is down.

`run()` returns only in these cases:

- `Ok(())` after `RobotHandle::stop()`.
- `Err(Error::Refused { reason, .. })` when the server answers `UNAUTHENTICATED` (`Refusal::Unauthenticated`), `PERMISSION_DENIED` (`Refusal::Retired`) or `NOT_FOUND` (`Refusal::NoSuchFleet`). The library does not connect again.

When `run()` returns, or its future is dropped, the handlers still running are dropped. Their tasks stay on disk as `running`, and the next start treats them as `on_restart` says.

Limits:

- The server sends nothing on an idle stream, so a link that goes silent without closing is found only by TCP keep-alive: probes start after 20 s of silence, every 5 s, and the connection is dropped after 3 unanswered. `http2_keep_alive` finds it sooner, but a gRPC server closes a connection that pings more often than it permits (grpc-java permits one ping in 5 minutes unless configured), so set it no lower than the server's limit.
- The server ends a robot's stream with `ABORTED` when the same robot id connects again. Two processes with one robot id keep taking the stream from each other; give each robot its own id.
- TLS is not covered by a test: the development server is plain text only.

## Updates and the outbox

`MILESTONE`, `DONE`, `FAILED` and `FAULT` go to the outbox on disk first. They are sent when made, after every reconnect, and every `resend_interval`, and leave the outbox on `UpdateAck`.

A task's updates go one at a time: the next one is sent when the one before it is acknowledged. This keeps a task's milestones in order and makes a milestone that is sent again always the last one the server has, which is how the server recognises a repeat. Updates of different tasks do not wait for each other.

A result made while the link is down stays in the outbox, across a process restart too, and reaches the server after the next `Welcome`. The handler is not run again for it.

## Cancel

On `CANCEL` the library drops the handler's future at its next `.await`, removes the task's updates from the outbox and keeps the task's key as `cancelled`, so the same `ASSIGN` seen again does not run it. No update is sent.

Code between two `.await`s is not interrupted. Work the handler started outside its own future, such as a spawned task or a motion already commanded, is not stopped by the library: give it a clone of the `Task` and stop it when `task.cancelled().await` resolves, or put the clean-up in a `Drop`.

The server sends `CANCEL` when it retires a robot. It keeps that robot's stream open; the robot's next connection is refused with `PERMISSION_DENIED`.

## Pause and resume

On `PAUSE` and `RESUME` the library writes the pause state to disk, acknowledges the command, and calls `on_pause` or `on_resume`. The callbacks run one at a time, in the order the commands came, and only when the state changed. A command with a key seen before is acknowledged and does nothing more.

The library does not stop a handler on `PAUSE`. A handler holds its work by calling `task.wait_if_paused().await` at the points where it is safe to stop.

The pause state is read from disk at start and sent in `Hello.paused`. `on_pause` is not called at start for a pause stored earlier; read `RobotHandle::is_paused()` instead.

## Restart

A task that was `running` on disk when `run()` starts was cut short by a process stop.

- `OnRestart::Rerun` (default): the handler runs again with `task.restarted()` true. Write the handler so a second run is safe: check where the robot is before moving it again. A task whose capability has no handler any more is answered with `FAULT`.
- `OnRestart::Fault`: the library sends `FAULT` for the task without running the handler, and the workflow's retry may give the task to another robot.

A task whose final update was already in the outbox is not run again; the update is sent.

## Reports

`RobotHandle::report(value)` sets the robot's current state, a JSON object. The library sends it as a `Report` at once if the link is up, and sends the latest one again after every `Welcome`. Reports are not written to disk and not acknowledged; a report made while the link is down is replaced by the next one.

`RobotHandle` is `Clone`. It also has `stop()`, `is_connected()` and `is_paused()`.

## Logging

The library logs through the [`log`](https://docs.rs/log) crate: connections and lost links at `info`, write failures and refusals at `error`. Nothing is printed unless the application installs a logger. The token is never logged.

## Tests

```sh
cargo test
```

The unit tests cover the store and the outbox. `tests/e2e.rs` runs scenarios S1 to S9 of `clients/README.md`, and five more cases, against `kin-robot-dev-server`. It starts the server itself, and the server needs Java 21: set `JAVA_HOME`, or have Homebrew's `openjdk@21` installed, which the tests look for. The end-to-end tests print `SKIPPED` and pass when the server is not installed; install it with `./gradlew :kin-robot-testkit:installDist`, or set `KIN_ROBOT_DEV_SERVER` to the start script.

S3 and S5 start `examples/e2e_worker.rs` as a separate process and kill it with SIGKILL. S4 and S5 cut the link with a TCP proxy in the test.
