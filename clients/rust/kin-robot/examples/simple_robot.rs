//! A robot for `kin-robot-dev-server`.
//!
//! Start the server from the repository root:
//!
//! ```sh
//! ./gradlew :kin-robot-testkit:installDist
//! kin/robot-testkit/build/install/kin-robot-dev-server/bin/kin-robot-dev-server --port 7443
//! ```
//!
//! Then, in `clients/rust/kin-robot`: `cargo run --example simple_robot`, and type
//! `task inspect-rack {"rack":"R-7"}` into the server's terminal. The server prints
//! `finished dev-inspect-rack-1 COMPLETED {...}` with the temperature under `data`.
//!
//! Environment: `KIN_URL` (default `http://127.0.0.1:7443`), `KIN_ROBOT_ID` (default `amr-1`), `KIN_ROBOT_TOKEN`
//! (set it when the server was started with `--token`), `KIN_ROBOT_STATE_DIR` (default `./kin-robot-state`).

use std::time::Duration;

use kin_robot::{Robot, Task, TaskError};
use serde_json::{json, Value};

#[tokio::main]
async fn main() -> Result<(), kin_robot::Error> {
    let var = |name: &str, default: &str| std::env::var(name).unwrap_or_else(|_| default.to_string());
    let robot_id = var("KIN_ROBOT_ID", "amr-1");

    let mut builder = Robot::builder(&robot_id, "amr", var("KIN_URL", "http://127.0.0.1:7443"))
        .location("hall-1")
        .state_dir(var("KIN_ROBOT_STATE_DIR", "./kin-robot-state"))
        .task("inspect-rack", |task: Task| async move {
            let rack = task.input().get("rack").and_then(Value::as_str).unwrap_or("?").to_string();
            println!("task {}: going to rack {rack}{}", task.id(), if task.restarted() { " (again, after a restart)" } else { "" });
            if rack == "none" {
                // FAILED: no robot can inspect a rack that does not exist.
                return Err(TaskError::failed(json!({"reason": "no such rack"})));
            }
            for percent in [25, 50, 75] {
                task.wait_if_paused().await;
                tokio::time::sleep(Duration::from_millis(500)).await;
                task.progress(json!({"percent": percent})).await;
            }
            task.milestone(json!({"stage": "at-rack", "rack": rack})).await;
            tokio::time::sleep(Duration::from_millis(500)).await;
            Ok(json!({"rack": rack, "temperature": 41}))
        })
        .on_pause(|| async { println!("paused: holding") })
        .on_resume(|| async { println!("resumed") });
    if let Ok(token) = std::env::var("KIN_ROBOT_TOKEN") {
        builder = builder.token(token);
    }
    let robot = builder.build()?;

    let handle = robot.handle();
    handle.report(json!({"battery": 80, "position": "dock"}));
    tokio::spawn(async move {
        if tokio::signal::ctrl_c().await.is_ok() {
            handle.stop();
        }
    });

    println!("robot {robot_id} is running; Ctrl-C stops it");
    robot.run().await
}
