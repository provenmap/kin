"""Robot client for Kin. Speaks the RobotLink protocol to a Kin runtime's RobotGateway."""

__version__ = "0.1.0"

from .errors import (AuthenticationError, ConnectionRefused, FleetNotFound, KinRobotError,  # noqa: E402
                     RobotRetired, StateDirLocked, TaskFailed)
from .robot import BlockingTask, Robot, Task  # noqa: E402

__all__ = [
    "Robot",
    "Task",
    "BlockingTask",
    "TaskFailed",
    "KinRobotError",
    "ConnectionRefused",
    "AuthenticationError",
    "RobotRetired",
    "FleetNotFound",
    "StateDirLocked",
    "__version__",
]
