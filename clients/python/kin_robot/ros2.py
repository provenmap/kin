"""A ROS 2 adapter: a Kin task becomes a ROS 2 action goal, and a topic becomes the robot's reports.

``rclpy`` is imported only when ``Ros2Bridge.action`` needs an ``ActionClient``, so ``import kin_robot``
and ``import kin_robot.ros2`` work on a machine without ROS 2.

Threads: ``rclpy`` calls its callbacks on the thread that spins the node's executor. The Kin client runs
on an asyncio event loop in another thread. The bridge moves each ``rclpy`` future's result to the loop
with ``add_done_callback`` and ``loop.call_soon_threadsafe``. The application must spin the node itself,
for example ``threading.Thread(target=rclpy.spin, args=(node,), daemon=True).start()``.

Tested with fakes of the ``rclpy`` surface it uses. Not run against ROS 2 or Nav2.
"""

import asyncio
import logging
import time
from typing import Any, Callable, Dict, Optional

from .errors import TaskFailed
from .robot import Robot, Task

log = logging.getLogger("kin_robot.ros2")

# action_msgs/msg/GoalStatus values, copied here so the module needs no ROS import.
STATUS_SUCCEEDED = 4
STATUS_CANCELED = 5
STATUS_ABORTED = 6

_STATUS_NAMES = {0: "UNKNOWN", 1: "ACCEPTED", 2: "EXECUTING", 3: "CANCELING",
                 STATUS_SUCCEEDED: "SUCCEEDED", STATUS_CANCELED: "CANCELED", STATUS_ABORTED: "ABORTED"}


class ActionFault(Exception):
    """The action could not finish the task on this robot. It is not ``TaskFailed``, so the task handler
    ends with ``FAULT`` and the workflow step's retry may give the task to another robot."""


def _await_rclpy(future: Any, loop: asyncio.AbstractEventLoop) -> "asyncio.Future[Any]":
    """An asyncio future, on ``loop``, that takes the result of an ``rclpy`` future set on another thread."""
    out: "asyncio.Future[Any]" = loop.create_future()

    def copy() -> None:
        if out.done():
            return
        try:
            error = future.exception()
            if error is not None:
                out.set_exception(error)
            else:
                out.set_result(future.result())
        except Exception as e:  # a cancelled rclpy future
            out.set_exception(e)

    def done(_: Any) -> None:
        try:
            loop.call_soon_threadsafe(copy)
        except RuntimeError:
            pass  # the loop is closed: the robot stopped

    future.add_done_callback(done)
    return out


def _cancel_when_accepted(sending: Any) -> None:
    try:
        handle = sending.result()
        if handle is not None and handle.accepted:
            handle.cancel_goal_async()
    except Exception:
        log.exception("Could not cancel a goal that was accepted after its task was cancelled")


class Ros2Bridge:
    """Maps Kin tasks to ROS 2 actions and ROS 2 topics to reports, for one node and one ``Robot``.

    ``action_client_factory(node, action_type, action_name)`` builds the action client; the default is
    ``rclpy.action.ActionClient``. Tests pass a fake.
    """

    def __init__(self, node: Any, robot: Robot,
                 action_client_factory: Optional[Callable[[Any, Any, str], Any]] = None):
        self.node = node
        self.robot = robot
        self._factory = action_client_factory
        self._clients: Dict[str, Any] = {}
        self._subscriptions: list = []

    def _client(self, action_type: Any, action_name: str) -> Any:
        factory = self._factory
        if factory is None:
            from rclpy.action import ActionClient  # imported here so the module loads without ROS 2
            factory = ActionClient
        return factory(self.node, action_type, action_name)

    def action(self, capability: str, action_type: Any, action_name: str, *,
               goal: Callable[[Any], Any],
               result: Optional[Callable[[Any], Any]] = None,
               feedback: Optional[Callable[[Any], Optional[dict]]] = None,
               feedback_as: str = "progress",
               server_timeout: float = 10.0) -> None:
        """Registers a Kin task handler for ``capability`` that runs one goal of a ROS 2 action.

        - ``goal(task.input)`` returns the action's ``Goal`` message.
        - ``result(result_msg)`` returns the task's result; without it the result is ``{}``. It may raise
          ``TaskFailed`` to send ``FAILED``.
        - ``feedback(feedback_msg)`` returns a dict to forward, or None to skip that message. It is called
          on the ``rclpy`` thread. ``feedback_as`` is ``"progress"`` (sent once if the link is up) or
          ``"milestone"`` (kept on disk until acknowledged).

        Outcomes: the action server not available within ``server_timeout`` seconds, a rejected goal, and
        a goal that ends ABORTED or CANCELED are ``FAULT``. SUCCEEDED is ``DONE``. When the Kin task is
        cancelled, or the robot stops, the goal is cancelled with ``cancel_goal_async()``; the handler
        does not wait for the action server's answer to that.
        """
        if feedback_as not in ("progress", "milestone"):
            raise ValueError("feedback_as must be 'progress' or 'milestone'")
        client = self._client(action_type, action_name)
        self._clients[capability] = client

        async def handler(task: Task) -> Any:
            loop = asyncio.get_running_loop()
            if not await loop.run_in_executor(None, lambda: client.wait_for_server(timeout_sec=server_timeout)):
                raise ActionFault("action server '%s' was not available within %ss" % (action_name, server_timeout))
            goal_msg = goal(task.input)

            def forward(detail: dict) -> None:
                send = task.milestone if feedback_as == "milestone" else task.progress
                asyncio.ensure_future(send(detail))

            def on_feedback(message: Any) -> None:
                # On the rclpy thread. rclpy passes the action's FeedbackMessage; the payload is .feedback.
                try:
                    detail = feedback(getattr(message, "feedback", message)) if feedback else None
                    if detail is not None:
                        loop.call_soon_threadsafe(forward, detail)
                except RuntimeError:
                    pass  # the loop is closed: the robot stopped
                except Exception:
                    log.exception("Task %s: the feedback function failed", task.id)

            sending = client.send_goal_async(goal_msg, feedback_callback=on_feedback if feedback else None)
            try:
                handle = await _await_rclpy(sending, loop)
            except asyncio.CancelledError:
                # Cancelled before the action server answered: cancel the goal once it is accepted.
                sending.add_done_callback(_cancel_when_accepted)
                raise
            if not handle.accepted:
                raise ActionFault("action server '%s' rejected the goal" % action_name)
            try:
                wrapped = await _await_rclpy(handle.get_result_async(), loop)
            except asyncio.CancelledError:
                try:
                    handle.cancel_goal_async()
                except Exception:
                    log.exception("Task %s: could not cancel the goal", task.id)
                raise
            if wrapped.status != STATUS_SUCCEEDED:
                raise ActionFault("action '%s' ended %s" % (
                    action_name, _STATUS_NAMES.get(wrapped.status, str(wrapped.status))))
            return result(wrapped.result) if result else {}

        self.robot.task(capability)(handler)

    def report_topic(self, topic: str, msg_type: Any, fn: Callable[[Any], Optional[dict]],
                     min_interval: float = 1.0, qos: Any = 10) -> Any:
        """Subscribes to ``topic`` and passes ``fn(msg)`` to ``robot.report``. At most one report every
        ``min_interval`` seconds; messages in between are dropped. ``fn`` may return None to skip one.
        Returns the subscription."""
        last = [float("-inf")]

        def on_message(msg: Any) -> None:
            now = time.monotonic()
            if now - last[0] < min_interval:
                return
            try:
                state = fn(msg)
            except Exception:
                log.exception("Topic %s: the report function failed", topic)
                return
            if state is None:
                return
            last[0] = now
            self.robot.report(state)

        subscription = self.node.create_subscription(msg_type, topic, on_message, qos)
        self._subscriptions.append(subscription)
        return subscription


__all__ = ["Ros2Bridge", "ActionFault", "TaskFailed", "STATUS_SUCCEEDED", "STATUS_CANCELED", "STATUS_ABORTED"]
