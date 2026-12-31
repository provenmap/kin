use std::sync::Arc;

use serde_json::{json, Value};
use tokio::sync::watch;

use crate::robot::Shared;

/// One assigned task, given to the handler registered for its capability.
///
/// A `Task` is cheap to clone, so a handler can move a copy into a task it spawns.
#[derive(Clone)]
pub struct Task {
    pub(crate) shared: Arc<Shared>,
    pub(crate) key: String,
    pub(crate) id: String,
    pub(crate) capability: String,
    pub(crate) input: Arc<Value>,
    pub(crate) restarted: bool,
    pub(crate) cancel: watch::Receiver<bool>,
    pub(crate) paused: watch::Receiver<bool>,
}

impl Task {
    /// The server's task id.
    pub fn id(&self) -> &str {
        &self.id
    }

    /// The idempotency key of the `ASSIGN` command. The handler runs once for one key.
    pub fn idempotency_key(&self) -> &str {
        &self.key
    }

    /// The capability the workflow asked for.
    pub fn capability(&self) -> &str {
        &self.capability
    }

    /// The task's input. An `ASSIGN` with no input gives an empty JSON object.
    pub fn input(&self) -> &Value {
        &self.input
    }

    /// True when the process stopped while this task was running and the handler is now run again
    /// ([`OnRestart::Rerun`](crate::OnRestart::Rerun)).
    pub fn restarted(&self) -> bool {
        self.restarted
    }

    /// Sends a `PROGRESS` update if the link is up. It is sent once and not kept: with the link down it is dropped.
    pub async fn progress(&self, detail: Value) {
        if self.is_cancelled() {
            return;
        }
        self.shared.send_progress(&self.id, &detail);
    }

    /// Records a `MILESTONE` on disk and sends it. It is sent again until the server acknowledges it.
    ///
    /// The server takes a milestone equal to the task's last one as a repeat and records it once.
    /// After the task is cancelled this does nothing.
    pub async fn milestone(&self, detail: Value) {
        self.shared.milestone(&self.key, detail);
    }

    /// True while the robot is paused by the server.
    pub fn is_paused(&self) -> bool {
        *self.paused.borrow()
    }

    /// Returns at once if the robot is not paused; otherwise waits for the server's `RESUME`.
    pub async fn wait_if_paused(&self) {
        let mut rx = self.paused.clone();
        if rx.wait_for(|paused| !*paused).await.is_err() {
            std::future::pending::<()>().await;
        }
    }

    /// True once the server has cancelled this task.
    pub fn is_cancelled(&self) -> bool {
        *self.cancel.borrow()
    }

    /// Resolves when the server cancels this task, and never if it does not.
    ///
    /// The library also drops the handler's future at its next `.await` after a cancel, so a handler needs this only
    /// to stop work it started elsewhere, such as a task it spawned with a clone of this `Task`.
    pub async fn cancelled(&self) {
        let mut rx = self.cancel.clone();
        if rx.wait_for(|cancelled| *cancelled).await.is_err() {
            std::future::pending::<()>().await;
        }
    }
}

impl std::fmt::Debug for Task {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Task")
            .field("id", &self.id)
            .field("idempotency_key", &self.key)
            .field("capability", &self.capability)
            .field("restarted", &self.restarted)
            .finish()
    }
}

/// How a handler says its task did not finish.
///
/// [`TaskError::failed`] is sent as `FAILED`: no robot can do the task, and the workflow step fails.
/// Every other error is sent as `FAULT`: this robot cannot, and the step's retry may give the task to another.
/// Any `std::error::Error` converts into a fault with `?`, with `{"error": "<its message>"}` as the detail.
///
/// `TaskError` does not implement `std::error::Error` itself; that is what lets every other error convert into it.
#[derive(Debug, Clone, PartialEq)]
pub struct TaskError {
    pub(crate) failed: bool,
    pub(crate) detail: Option<Value>,
}

impl TaskError {
    /// The task cannot be done by any robot. Sent as `FAILED` with this detail.
    pub fn failed(detail: impl Into<Value>) -> Self {
        TaskError {
            failed: true,
            detail: Some(detail.into()),
        }
    }

    /// This robot cannot finish the task. Sent as `FAULT` with this detail.
    pub fn fault(detail: impl Into<Value>) -> Self {
        TaskError {
            failed: false,
            detail: Some(detail.into()),
        }
    }

    /// True for an error made with [`TaskError::failed`].
    pub fn is_failed(&self) -> bool {
        self.failed
    }

    /// The detail sent with the update.
    pub fn detail(&self) -> Option<&Value> {
        self.detail.as_ref()
    }
}

impl<E: std::error::Error> From<E> for TaskError {
    fn from(e: E) -> Self {
        TaskError::fault(json!({ "error": e.to_string() }))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_ordinary_error_is_a_fault_and_failed_is_failed() {
        fn parse() -> Result<Value, TaskError> {
            let n: i32 = "x".parse()?;
            Ok(json!(n))
        }
        let e = parse().unwrap_err();
        assert!(!e.is_failed());
        assert_eq!(e.detail(), Some(&json!({"error": "invalid digit found in string"})));

        let e = TaskError::failed(json!({"reason": "no such rack"}));
        assert!(e.is_failed());
        assert!(!TaskError::fault("stuck").is_failed());
    }
}
