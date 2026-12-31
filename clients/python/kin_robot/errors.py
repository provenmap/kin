"""The errors the library raises."""

from typing import Any


class KinRobotError(Exception):
    """Base class for the library's own errors."""


class TaskFailed(Exception):
    """Raise this in a task handler when no robot can do the task. The library sends ``FAILED`` and the
    workflow step fails for good. Any other error is sent as ``FAULT``, and the step's retry may give the
    task to another robot.

    ``detail`` is sent as the update's ``detail_json``. A string becomes ``{"error": <string>}``.
    """

    def __init__(self, detail: Any = None):
        super().__init__(detail)
        self.detail = detail


class ConnectionRefused(KinRobotError):
    """The server refused the robot for good. ``Robot.run()`` and ``Robot.serve()`` raise a subclass of
    this and do not connect again. ``code`` is the gRPC status code name; ``details`` is the server's text.
    """

    def __init__(self, code: str, details: str):
        super().__init__("%s: %s" % (code, details))
        self.code = code
        self.details = details


class AuthenticationError(ConnectionRefused):
    """``UNAUTHENTICATED``: the server refused the token."""


class RobotRetired(ConnectionRefused):
    """``PERMISSION_DENIED``: the robot is retired on the server."""


class FleetNotFound(ConnectionRefused):
    """``NOT_FOUND``: the server has no fleet with this name."""


class StateDirLocked(KinRobotError):
    """Another process is using the same state directory for the same robot id."""
