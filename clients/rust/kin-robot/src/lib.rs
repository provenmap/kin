//! The library that runs on a robot and speaks the `RobotLink` protocol to a Kin runtime's `RobotGateway`.
//!
//! A [`Robot`] holds one two-way gRPC stream to the server. It says `Hello`, sends heartbeats, acknowledges every
//! command, runs the handler registered for a task's capability once for one idempotency key, and keeps `MILESTONE`,
//! `DONE`, `FAILED` and `FAULT` updates on disk until the server acknowledges them. When the stream ends it connects
//! again. The rules it follows are in `clients/README.md` of the Kin repository.
//!
//! See [`Robot`] for an example, and the crate's `README.md` for the options, the state directory and the limits.

mod error;
mod robot;
mod store;
mod task;

pub(crate) mod proto {
    #![allow(missing_docs)]
    tonic::include_proto!("kin.robot.v1");
}

pub use error::{Error, Refusal};
pub use robot::{OnRestart, Robot, RobotBuilder, RobotHandle};
pub use task::{Task, TaskError};
