//! The robot process the end-to-end tests start and kill (scenarios S3 and S5). Not an example to copy:
//! see `simple_robot.rs` for that.
//!
//! `e2e_worker <robot-id> <url> <token> <capability> <state-dir> <record-file>`
//!
//! Each handler run appends `run <task-id> restarted=<bool>` to the record file. A first run then sleeps for the
//! input's `sleep_ms`; a run after a restart returns at once.

use std::io::Write;
use std::time::Duration;

use kin_robot::{Robot, Task, TaskError};
use serde_json::{json, Value};

#[tokio::main]
async fn main() -> Result<(), kin_robot::Error> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let [robot_id, url, token, capability, state_dir, record_file] = args.as_slice() else {
        eprintln!("usage: e2e_worker <robot-id> <url> <token> <capability> <state-dir> <record-file>");
        std::process::exit(2);
    };
    let record_file = record_file.clone();
    Robot::builder(robot_id, "amr", url)
        .token(token)
        .state_dir(state_dir)
        .task(capability, move |task: Task| {
            let record_file = record_file.clone();
            async move {
                let mut f = std::fs::OpenOptions::new().create(true).append(true).open(&record_file)?;
                writeln!(f, "run {} restarted={}", task.id(), task.restarted())?;
                f.sync_all()?;
                if !task.restarted() {
                    let ms = task.input().get("sleep_ms").and_then(Value::as_u64).unwrap_or(0);
                    tokio::time::sleep(Duration::from_millis(ms)).await;
                }
                Ok::<Value, TaskError>(json!({"restarted": task.restarted()}))
            }
        })
        .build()?
        .run()
        .await
}
