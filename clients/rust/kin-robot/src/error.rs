use std::fmt;

/// Why [`Robot::run`](crate::Robot::run) or [`RobotBuilder::build`](crate::RobotBuilder::build) stopped.
#[derive(Debug)]
pub enum Error {
    /// An option is missing or cannot be used, such as an endpoint that is not a URL.
    Config(String),
    /// The state directory could not be read or written.
    Store(std::io::Error),
    /// The server refused the robot for good. The library does not connect again.
    Refused {
        /// Which of the three permanent refusals it was.
        reason: Refusal,
        /// The server's description.
        message: String,
    },
}

/// The refusals after which the library stops connecting.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Refusal {
    /// gRPC `UNAUTHENTICATED`: the token was refused.
    Unauthenticated,
    /// gRPC `PERMISSION_DENIED`: the robot is retired.
    Retired,
    /// gRPC `NOT_FOUND`: the server has no fleet with this name.
    NoSuchFleet,
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::Config(m) => write!(f, "configuration: {m}"),
            Error::Store(e) => write!(f, "state directory: {e}"),
            Error::Refused { reason, message } => {
                let what = match reason {
                    Refusal::Unauthenticated => "the token was refused (UNAUTHENTICATED)",
                    Refusal::Retired => "the robot is retired (PERMISSION_DENIED)",
                    Refusal::NoSuchFleet => "the server has no such fleet (NOT_FOUND)",
                };
                if message.is_empty() {
                    write!(f, "{what}")
                } else {
                    write!(f, "{what}: {message}")
                }
            }
        }
    }
}

impl std::error::Error for Error {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Error::Store(e) => Some(e),
            _ => None,
        }
    }
}
