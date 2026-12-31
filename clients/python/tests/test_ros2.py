"""The ROS 2 adapter against fakes of the rclpy surface it uses. Nothing here runs ROS 2."""

import asyncio
import sys
import threading
from types import SimpleNamespace

import pytest

from kin_robot import TaskFailed
from kin_robot.ros2 import (STATUS_ABORTED, STATUS_CANCELED, STATUS_SUCCEEDED, ActionFault, Ros2Bridge)

from .helpers import eventually


class FakeFuture:
    """The part of rclpy.task.Future the adapter uses. Callbacks run on the thread that sets the result,
    as they do on the rclpy executor thread."""

    def __init__(self):
        self._done = False
        self._result = None
        self._callbacks = []
        self._lock = threading.Lock()

    def add_done_callback(self, cb):
        with self._lock:
            if not self._done:
                self._callbacks.append(cb)
                return
        cb(self)

    def set_result(self, value):
        with self._lock:
            self._done, self._result = True, value
            callbacks, self._callbacks = self._callbacks, []
        for cb in callbacks:
            cb(self)

    def result(self):
        return self._result

    def exception(self):
        return None


def from_ros_thread(fn, *args):
    """Calls fn on another thread, as the rclpy executor would, and waits for it."""
    t = threading.Thread(target=fn, args=args)
    t.start()
    t.join()


class FakeGoalHandle:
    def __init__(self, accepted=True):
        self.accepted = accepted
        self.result_future = FakeFuture()
        self.cancel_requests = 0

    def get_result_async(self):
        return self.result_future

    def cancel_goal_async(self):
        self.cancel_requests += 1
        return FakeFuture()


class FakeActionClient:
    def __init__(self, node, action_type, action_name):
        self.node, self.action_type, self.action_name = node, action_type, action_name
        self.available = True
        self.goals = []
        self.feedback_callback = None
        self.send_future = None
        self.wait_timeouts = []

    def wait_for_server(self, timeout_sec=None):
        self.wait_timeouts.append(timeout_sec)
        return self.available

    def send_goal_async(self, goal, feedback_callback=None):
        self.goals.append(goal)
        self.feedback_callback = feedback_callback
        self.send_future = FakeFuture()
        return self.send_future


class FakeNode:
    def __init__(self):
        self.subscriptions = []

    def create_subscription(self, msg_type, topic, callback, qos):
        self.subscriptions.append((msg_type, topic, callback, qos))
        return callback


class FakeRobot:
    """Stands in for kin_robot.Robot: keeps the handlers the bridge registers and the reports it makes."""

    def __init__(self):
        self.handlers = {}
        self.reports = []

    def task(self, capability):
        def register(fn):
            self.handlers[capability] = fn
            return fn
        return register

    def report(self, state):
        self.reports.append(state)


class FakeTask:
    def __init__(self, input):
        self.id = "t1"
        self.input = input
        self.progressed = []
        self.milestones = []

    async def progress(self, detail=None):
        self.progressed.append(detail)
        return True

    async def milestone(self, detail=None):
        self.milestones.append(detail)


def bridge_with_action(**kw):
    robot, clients = FakeRobot(), []

    def factory(node, action_type, action_name):
        clients.append(FakeActionClient(node, action_type, action_name))
        return clients[-1]

    bridge = Ros2Bridge(FakeNode(), robot, action_client_factory=factory)
    kw.setdefault("goal", lambda input: {"pose": input["to"]})
    bridge.action("move", "NavigateToPose", "navigate_to_pose", **kw)
    return bridge, robot, clients[0]


async def start(robot, client, input):
    task = FakeTask(input)
    running = asyncio.ensure_future(robot.handlers["move"](task))
    await eventually(lambda: client.send_future is not None or running.done(), what="the goal to be sent")
    return task, running


def test_importing_the_adapter_does_not_import_rclpy():
    import kin_robot.ros2  # noqa: F401
    assert "rclpy" not in sys.modules


async def test_a_succeeded_goal_is_the_tasks_result_and_feedback_is_progress():
    _, robot, client = bridge_with_action(
        result=lambda r: {"recoveries": r.number_of_recoveries},
        feedback=lambda f: {"remaining": f.distance_remaining} if f.distance_remaining > 0 else None)
    assert (client.action_type, client.action_name) == ("NavigateToPose", "navigate_to_pose")
    task, running = await start(robot, client, {"to": "rack-7"})
    assert client.goals == [{"pose": "rack-7"}]
    assert client.wait_timeouts == [10.0]

    handle = FakeGoalHandle()
    from_ros_thread(client.send_future.set_result, handle)
    # rclpy passes a FeedbackMessage; the action's feedback is its .feedback field.
    from_ros_thread(client.feedback_callback, SimpleNamespace(feedback=SimpleNamespace(distance_remaining=3.5)))
    from_ros_thread(client.feedback_callback, SimpleNamespace(feedback=SimpleNamespace(distance_remaining=0.0)))
    await eventually(lambda: task.progressed == [{"remaining": 3.5}], what="the feedback as progress")
    assert not running.done()

    from_ros_thread(handle.result_future.set_result,
                    SimpleNamespace(status=STATUS_SUCCEEDED, result=SimpleNamespace(number_of_recoveries=2)))
    assert await asyncio.wait_for(running, 5) == {"recoveries": 2}
    assert task.milestones == [] and handle.cancel_requests == 0


async def test_feedback_can_be_forwarded_as_milestones_and_no_result_function_gives_an_empty_result():
    _, robot, client = bridge_with_action(feedback=lambda f: {"stage": f.stage}, feedback_as="milestone")
    task, running = await start(robot, client, {"to": "rack-7"})
    handle = FakeGoalHandle()
    from_ros_thread(client.send_future.set_result, handle)
    from_ros_thread(client.feedback_callback, SimpleNamespace(feedback=SimpleNamespace(stage="at-rack")))
    await eventually(lambda: task.milestones == [{"stage": "at-rack"}], what="the feedback as a milestone")
    from_ros_thread(handle.result_future.set_result, SimpleNamespace(status=STATUS_SUCCEEDED, result=None))
    assert await asyncio.wait_for(running, 5) == {}
    assert task.progressed == []


async def test_without_a_feedback_function_no_feedback_callback_is_given():
    _, robot, client = bridge_with_action()
    _, running = await start(robot, client, {"to": "rack-7"})
    assert client.feedback_callback is None
    running.cancel()


async def test_a_rejected_goal_is_a_fault():
    _, robot, client = bridge_with_action()
    _, running = await start(robot, client, {"to": "rack-7"})
    from_ros_thread(client.send_future.set_result, FakeGoalHandle(accepted=False))
    with pytest.raises(ActionFault, match="rejected"):
        await asyncio.wait_for(running, 5)
    assert not issubclass(ActionFault, TaskFailed)


@pytest.mark.parametrize("status, name", [(STATUS_ABORTED, "ABORTED"), (STATUS_CANCELED, "CANCELED")])
async def test_an_aborted_or_cancelled_goal_is_a_fault(status, name):
    _, robot, client = bridge_with_action()
    _, running = await start(robot, client, {"to": "rack-7"})
    handle = FakeGoalHandle()
    from_ros_thread(client.send_future.set_result, handle)
    from_ros_thread(handle.result_future.set_result, SimpleNamespace(status=status, result=None))
    with pytest.raises(ActionFault, match=name):
        await asyncio.wait_for(running, 5)


async def test_a_missing_action_server_is_a_fault_and_no_goal_is_sent():
    _, robot, client = bridge_with_action(server_timeout=0.5)
    client.available = False
    with pytest.raises(ActionFault, match="not available"):
        await robot.handlers["move"](FakeTask({"to": "rack-7"}))
    assert client.goals == [] and client.wait_timeouts == [0.5]


async def test_cancelling_the_kin_task_cancels_the_goal():
    _, robot, client = bridge_with_action()
    _, running = await start(robot, client, {"to": "rack-7"})
    handle = FakeGoalHandle()
    from_ros_thread(client.send_future.set_result, handle)
    await asyncio.sleep(0.05)
    running.cancel()
    with pytest.raises(asyncio.CancelledError):
        await running
    assert handle.cancel_requests == 1


async def test_a_task_cancelled_before_the_goal_is_accepted_cancels_the_goal_when_it_is():
    _, robot, client = bridge_with_action()
    _, running = await start(robot, client, {"to": "rack-7"})
    running.cancel()
    with pytest.raises(asyncio.CancelledError):
        await running
    handle = FakeGoalHandle()
    from_ros_thread(client.send_future.set_result, handle)
    assert handle.cancel_requests == 1


async def test_the_result_function_may_raise_task_failed():
    def result(r):
        raise TaskFailed({"reason": "no such rack"})

    _, robot, client = bridge_with_action(result=result)
    _, running = await start(robot, client, {"to": "rack-7"})
    handle = FakeGoalHandle()
    from_ros_thread(client.send_future.set_result, handle)
    from_ros_thread(handle.result_future.set_result, SimpleNamespace(status=STATUS_SUCCEEDED, result=None))
    with pytest.raises(TaskFailed):
        await asyncio.wait_for(running, 5)


def test_feedback_as_is_checked():
    with pytest.raises(ValueError):
        bridge_with_action(feedback_as="report")


def test_a_topic_becomes_reports_at_most_once_per_interval(monkeypatch):
    import kin_robot.ros2 as ros2
    now = [100.0]
    monkeypatch.setattr(ros2.time, "monotonic", lambda: now[0])
    robot, node = FakeRobot(), FakeNode()
    bridge = Ros2Bridge(node, robot, action_client_factory=FakeActionClient)
    bridge.report_topic("/amcl_pose", "PoseWithCovarianceStamped",
                        lambda m: None if m.x is None else {"x": m.x}, min_interval=1.0)
    msg_type, topic, callback, qos = node.subscriptions[0]
    assert (msg_type, topic, qos) == ("PoseWithCovarianceStamped", "/amcl_pose", 10)

    callback(SimpleNamespace(x=1.0))
    now[0] = 100.5
    callback(SimpleNamespace(x=2.0))       # inside the interval: dropped
    now[0] = 101.1
    callback(SimpleNamespace(x=None))      # the function returns None: skipped, and the interval is not used up
    callback(SimpleNamespace(x=3.0))
    assert robot.reports == [{"x": 1.0}, {"x": 3.0}]


async def test_the_bridge_registers_its_handler_on_a_real_robot(tmp_path):
    from kin_robot import Robot
    robot = Robot("amr-1", fleet="amr", url="127.0.0.1:1", state_dir=str(tmp_path), tls=False)
    Ros2Bridge(FakeNode(), robot, action_client_factory=FakeActionClient).action(
        "move", "NavigateToPose", "navigate_to_pose", goal=lambda i: i)
    assert robot.capabilities == ["move"] and "move" in robot._handlers
