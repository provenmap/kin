"""The client's rules against a scripted RobotLink server in this process (tests/fake_gateway.py)."""

import asyncio
import json
import time

import grpc
import pytest

from kin_robot import (AuthenticationError, FleetNotFound, Robot, RobotRetired, StateDirLocked, TaskFailed)
from kin_robot._proto import robot_link_pb2 as pb

from .fake_gateway import FakeGateway
from .helpers import eventually

U = pb.TaskUpdate


@pytest.fixture
async def gateway():
    g = await FakeGateway().start()
    yield g
    await g.stop()


class Running:
    """Runs robots for a test and stops them at its end."""

    def __init__(self, gateway, tmp_path):
        self.gateway = gateway
        self.tmp_path = tmp_path
        self.started = []

    def robot(self, robot_id="amr-1", **kw):
        kw.setdefault("state_dir", str(self.tmp_path / "state"))
        kw.setdefault("reconnect_min", 0.05)
        kw.setdefault("reconnect_max", 0.2)
        kw.setdefault("resend_interval", 0.2)
        return Robot(robot_id, fleet="amr", url=self.gateway.url, token="TOKEN", tls=False, **kw)

    async def start(self, robot):
        serving = asyncio.ensure_future(robot.serve())
        self.started.append((robot, serving))
        await eventually(lambda: robot.connected or serving.done(), what="the robot to connect")
        return serving

    async def stop_all(self):
        for robot, serving in self.started:
            await robot.stop()
            await asyncio.gather(serving, return_exceptions=True)


@pytest.fixture
async def run(gateway, tmp_path):
    r = Running(gateway, tmp_path)
    yield r
    await r.stop_all()


async def test_hello_carries_identity_and_the_token_and_heartbeats_follow(gateway, run):
    robot = run.robot(capabilities=["move"], location="hall-1")

    @robot.task("inspect-rack")
    async def inspect(task):
        return {}

    await run.start(robot)
    hello = gateway.hellos[0]
    assert (hello.robot_id, hello.fleet, hello.location) == ("amr-1", "amr", "hall-1")
    assert list(hello.capabilities) == ["move", "inspect-rack"]
    assert hello.client.startswith("kin-robot-python/")
    assert list(hello.held_task_ids) == [] and hello.paused is False
    # The fake asks for a heartbeat every 50 ms.
    await eventually(lambda: gateway.heartbeats() >= 3, what="heartbeats")


async def test_a_repeated_assign_is_acknowledged_and_not_run_again_and_the_final_update_is_sent_again(gateway, run):
    robot = run.robot()
    runs = []

    @robot.task("move")
    async def move(task):
        runs.append((task.id, task.capability, task.input, task.restarted))
        return {"at": "rack-7"}

    await run.start(robot)
    gateway.assign("t1", "t1/a1", "move", '{"to":"rack-7"}')
    await eventually(lambda: gateway.updates(U.DONE), what="DONE")
    first = gateway.updates(U.DONE)[0]
    assert (first.task_id, json.loads(first.detail_json)) == ("t1", {"at": "rack-7"})
    await eventually(lambda: robot._store.outbox() == [], what="the acknowledgement")

    gateway.assign("t1", "t1/a1", "move", '{"to":"rack-7"}')
    await eventually(lambda: len(gateway.updates(U.DONE)) == 2, what="the final update again")
    assert gateway.updates(U.DONE)[1].update_id == first.update_id
    assert gateway.command_acks() == ["t1/a1", "t1/a1"]
    assert runs == [("t1", "move", {"to": "rack-7"}, False)]


async def test_an_assign_seen_again_while_the_handler_runs_does_nothing_more(gateway, run):
    robot = run.robot()
    runs = []
    release = asyncio.Event()

    @robot.task("move")
    async def move(task):
        runs.append(1)
        await release.wait()

    await run.start(robot)
    gateway.assign("t1", "t1/a1", "move")
    gateway.assign("t1", "t1/a1", "move")
    await eventually(lambda: len(gateway.command_acks()) == 2, what="two acknowledgements")
    release.set()
    await eventually(lambda: gateway.updates(U.DONE), what="DONE")
    assert runs == [1]
    # A handler that returns nothing sends DONE with no detail.
    assert gateway.updates(U.DONE)[0].detail_json == ""


async def test_no_handler_for_the_capability_is_fault(gateway, run):
    robot = run.robot(capabilities=["lift"])
    await run.start(robot)
    gateway.assign("t1", "t1/a1", "lift")
    await eventually(lambda: gateway.updates(U.FAULT), what="FAULT")
    assert "no handler" in json.loads(gateway.updates(U.FAULT)[0].detail_json)["error"]
    assert gateway.command_acks() == ["t1/a1"]


async def test_task_failed_is_failed_and_any_other_error_is_fault(gateway, run):
    robot = run.robot()

    @robot.task("never")
    async def never(task):
        raise TaskFailed({"reason": "rack is gone"})

    @robot.task("text")
    async def text(task):
        raise TaskFailed("rack is gone")

    @robot.task("broken")
    async def broken(task):
        raise ValueError("wheel stuck")

    @robot.task("unserialisable")
    async def unserialisable(task):
        return {"x": object()}

    await run.start(robot)
    gateway.assign("t1", "t1/a1", "never")
    gateway.assign("t2", "t2/a1", "text")
    gateway.assign("t3", "t3/a1", "broken")
    gateway.assign("t4", "t4/a1", "unserialisable")
    await eventually(lambda: len(gateway.updates()) == 4, what="four final updates")
    by_task = {u.task_id: (u.status, json.loads(u.detail_json)) for u in gateway.updates()}
    assert by_task["t1"] == (U.FAILED, {"reason": "rack is gone"})
    assert by_task["t2"] == (U.FAILED, {"error": "rack is gone"})
    assert by_task["t3"] == (U.FAULT, {"error": "ValueError: wheel stuck"})
    assert by_task["t4"][0] == U.FAULT and "not JSON" in by_task["t4"][1]["error"]


async def test_a_plain_function_handler_runs_in_a_thread(gateway, run):
    robot = run.robot()
    seen = {}

    @robot.task("scan")
    def scan(task):
        import threading
        seen["thread"] = threading.current_thread() is not threading.main_thread()
        seen["input"] = task.input
        task.milestone({"stage": "scanning"})
        seen["progress_sent"] = task.progress({"percent": 50})
        task.wait_if_paused()
        return {"codes": 3}

    await run.start(robot)
    gateway.assign("t1", "t1/a1", "scan", '{"shelf":2}')
    await eventually(lambda: gateway.updates(U.DONE), what="DONE")
    assert seen == {"thread": True, "input": {"shelf": 2}, "progress_sent": True}
    assert [u.status for u in gateway.updates()] == [U.MILESTONE, U.PROGRESS, U.DONE]
    assert json.loads(gateway.updates(U.DONE)[0].detail_json) == {"codes": 3}


async def test_updates_are_sent_again_until_acknowledged(gateway, run):
    gateway.ack_updates = False
    robot = run.robot(resend_interval=0.1)

    @robot.task("move")
    async def move(task):
        await task.progress({"percent": 10})
        await task.milestone({"stage": "at-rack"})
        return {"ok": True}

    await run.start(robot)
    gateway.assign("t1", "t1/a1", "move")
    await eventually(lambda: len(gateway.updates(U.DONE)) >= 3 and len(gateway.updates(U.MILESTONE)) >= 3,
                     what="the same updates sent three times")
    assert len({u.update_id for u in gateway.updates(U.DONE)}) == 1
    assert len({u.update_id for u in gateway.updates(U.MILESTONE)}) == 1
    # PROGRESS is sent once and never again.
    assert len(gateway.updates(U.PROGRESS)) == 1
    assert [e.status for e in robot._store.outbox()] == [U.MILESTONE, U.DONE]

    for entry in robot._store.outbox():
        gateway.ack(entry.update_id)
    await eventually(lambda: robot._store.outbox() == [], what="the outbox to empty")
    count = len(gateway.updates())
    await asyncio.sleep(0.35)
    assert len(gateway.updates()) == count


async def test_updates_made_while_the_link_is_down_arrive_after_the_reconnect_and_progress_is_dropped(gateway, run):
    robot = run.robot(reconnect_min=0.3, reconnect_max=0.3)
    go = asyncio.Event()
    sent = {}

    @robot.task("move")
    async def move(task):
        await go.wait()
        sent["progress"] = await task.progress({"percent": 10})
        await task.milestone({"stage": "at-rack"})
        return {"ok": True}

    await run.start(robot)
    gateway.assign("t1", "t1/a1", "move")
    await eventually(lambda: gateway.command_acks(), what="the acknowledgement")
    gateway.drop()
    await eventually(lambda: not robot.connected, what="the link to go down")
    go.set()
    await eventually(lambda: len(robot._store.outbox()) == 2, what="the outbox to hold both updates")
    assert gateway.updates() == []

    await eventually(lambda: gateway.updates(U.DONE), what="DONE after the reconnect")
    assert sent == {"progress": False}
    assert [u.status for u in gateway.updates()] == [U.MILESTONE, U.DONE]
    # The second Hello lists the task: its final update was not acknowledged yet.
    assert list(gateway.hellos[1].held_task_ids) == ["t1"]


async def test_cancel_stops_the_handler_drops_its_updates_and_sends_nothing(gateway, run):
    gateway.ack_updates = False
    robot = run.robot()
    events = []

    @robot.task("move")
    async def move(task):
        await task.milestone({"stage": "leaving"})
        events.append("started")
        try:
            await asyncio.sleep(60)
        except asyncio.CancelledError:
            events.append("cancelled")
            raise

    await run.start(robot)
    gateway.assign("t1", "t1/a1", "move")
    await eventually(lambda: events == ["started"], what="the handler to start")
    assert len(robot._store.outbox()) == 1
    gateway.command(pb.Command.CANCEL, "t1", "t1/a1/cancel")
    await eventually(lambda: events == ["started", "cancelled"], what="the handler to be cancelled")
    await eventually(lambda: "t1/a1/cancel" in gateway.command_acks(), what="the CANCEL acknowledgement")
    assert robot._store.outbox() == []
    assert robot._store.held_task_ids() == []
    seen = len(gateway.updates())
    # The same ASSIGN again does not start the cancelled task again.
    gateway.assign("t1", "t1/a1", "move")
    await eventually(lambda: gateway.command_acks().count("t1/a1") == 2, what="the repeat's acknowledgement")
    await asyncio.sleep(0.3)
    assert events == ["started", "cancelled"]
    assert [u.status for u in gateway.updates()[seen:]] == []
    assert not gateway.updates(U.DONE) and not gateway.updates(U.FAULT) and not gateway.updates(U.FAILED)


async def test_cancel_for_a_finished_task_drops_its_unacknowledged_final_update(gateway, run):
    gateway.ack_updates = False
    robot = run.robot()

    @robot.task("move")
    async def move(task):
        return {}

    await run.start(robot)
    gateway.assign("t1", "t1/a1", "move")
    await eventually(lambda: gateway.updates(U.DONE), what="DONE")
    gateway.command(pb.Command.CANCEL, "t1", "t1/closed")
    await eventually(lambda: robot._store.outbox() == [], what="the outbox to empty")
    assert "t1/closed" in gateway.command_acks()


async def test_cancel_sets_the_flag_a_plain_handler_reads(gateway, run):
    robot = run.robot()
    seen = []

    @robot.task("scan")
    def scan(task):
        seen.append("started")
        deadline = time.monotonic() + 10
        while not task.cancelled and time.monotonic() < deadline:
            time.sleep(0.01)
        seen.append("cancelled" if task.cancelled else "timeout")
        return {"ignored": True}

    await run.start(robot)
    gateway.assign("t1", "t1/a1", "scan")
    await eventually(lambda: seen == ["started"], what="the handler to start")
    gateway.command(pb.Command.CANCEL, "t1", "t1/a1/cancel")
    await eventually(lambda: seen == ["started", "cancelled"], what="the handler to see the cancel")
    await asyncio.sleep(0.2)
    assert gateway.updates() == []


async def test_pause_and_resume_call_the_callbacks_once_and_the_state_is_kept_on_disk(gateway, run):
    robot = run.robot()
    calls = []
    order = []

    @robot.on_pause
    async def hold():
        calls.append("pause")

    @robot.on_resume
    def go():
        calls.append("resume")

    @robot.task("move")
    async def move(task):
        order.append("before")
        await task.wait_if_paused()
        order.append("after paused=%s" % task.paused)
        return {}

    serving = await run.start(robot)
    gateway.command(pb.Command.PAUSE, "", "amr-1/pause#1")
    gateway.command(pb.Command.PAUSE, "", "amr-1/pause#1")
    await eventually(lambda: gateway.command_acks() == ["amr-1/pause#1"] * 2, what="both acknowledgements")
    await eventually(lambda: calls == ["pause"], what="the pause callback")
    assert robot.paused

    gateway.assign("t1", "t1/a1", "move")
    await eventually(lambda: order == ["before"], what="the handler to wait")
    await asyncio.sleep(0.1)
    assert order == ["before"]

    # A restart keeps the pause state and says so in Hello.
    await robot.stop()
    await serving
    again = run.robot()
    again.task("move")(move)
    again.on_resume(go)
    await run.start(again)
    assert again.paused and gateway.hellos[-1].paused is True
    assert list(gateway.hellos[-1].held_task_ids) == ["t1"]

    gateway.command(pb.Command.RESUME, "", "amr-1/pause#2")
    await eventually(lambda: calls == ["pause", "resume"], what="the resume callback")
    await eventually(lambda: gateway.updates(U.DONE), what="DONE after the resume")
    assert order == ["before", "before", "after paused=False"]
    assert not again.paused


async def test_a_task_running_at_the_stop_is_run_again_with_the_restart_flag(gateway, run):
    robot = run.robot()
    flags = []

    async def move(task):
        flags.append(task.restarted)
        if not task.restarted:
            await asyncio.sleep(60)
        return {"restarted": task.restarted}

    robot.task("move")(move)
    serving = await run.start(robot)
    gateway.assign("t1", "t1/a1", "move")
    await eventually(lambda: flags == [False], what="the first run")
    await robot.stop()
    await serving
    assert gateway.updates() == []

    again = run.robot()
    again.task("move")(move)
    await run.start(again)
    await eventually(lambda: gateway.updates(U.DONE), what="DONE from the second run")
    assert flags == [False, True]
    assert json.loads(gateway.updates(U.DONE)[0].detail_json) == {"restarted": True}
    assert list(gateway.hellos[-1].held_task_ids) == ["t1"]


async def test_on_restart_fault_sends_fault_and_does_not_run_the_handler(gateway, run):
    robot = run.robot()
    runs = []

    async def move(task):
        runs.append(task.restarted)
        await asyncio.sleep(60)

    robot.task("move")(move)
    serving = await run.start(robot)
    gateway.assign("t1", "t1/a1", "move")
    await eventually(lambda: runs == [False], what="the first run")
    await robot.stop()
    await serving

    again = run.robot(on_restart="fault")
    again.task("move")(move)
    await run.start(again)
    await eventually(lambda: gateway.updates(U.FAULT), what="FAULT")
    assert "restarted" in json.loads(gateway.updates(U.FAULT)[0].detail_json)["error"]
    assert runs == [False]


async def test_the_latest_report_is_sent_and_sent_again_after_a_reconnect(gateway, run):
    robot = run.robot()
    robot.report({"battery": 90})
    robot.report({"battery": 80})
    await run.start(robot)
    await eventually(lambda: gateway.reports() == ['{"battery": 80}'], what="the report set before the start")
    robot.report({"battery": 79})
    await eventually(lambda: len(gateway.reports()) == 2, what="the next report")
    gateway.drop()
    await eventually(lambda: len(gateway.hellos) == 2 and len(gateway.reports()) == 3, what="the report again")
    assert [json.loads(r) for r in gateway.reports()] == [{"battery": 80}, {"battery": 79}, {"battery": 79}]


async def test_report_may_be_called_from_another_thread(gateway, run):
    robot = run.robot()
    await run.start(robot)
    await asyncio.get_running_loop().run_in_executor(None, robot.report, {"battery": 55})
    await eventually(lambda: gateway.reports() == ['{"battery": 55}'], what="the report")


@pytest.mark.parametrize("code, error", [
    (grpc.StatusCode.UNAUTHENTICATED, AuthenticationError),
    (grpc.StatusCode.PERMISSION_DENIED, RobotRetired),
    (grpc.StatusCode.NOT_FOUND, FleetNotFound),
])
async def test_a_permanent_refusal_raises_and_the_client_does_not_connect_again(gateway, run, code, error):
    gateway.refuse = code
    robot = run.robot()
    with pytest.raises(error) as raised:
        await asyncio.wait_for(robot.serve(), 10)
    assert raised.value.code == code.name
    await asyncio.sleep(0.5)
    assert gateway.connects == 1


async def test_other_stream_errors_are_retried_with_a_growing_wait(gateway, run):
    gateway.refuse = grpc.StatusCode.UNAVAILABLE
    robot = run.robot(reconnect_min=0.05, reconnect_max=0.2)
    serving = asyncio.ensure_future(robot.serve())
    run.started.append((robot, serving))
    await eventually(lambda: gateway.connects >= 4, what="four attempts")
    assert not serving.done()
    gateway.refuse = None
    await eventually(lambda: robot.connected, what="the robot to connect")


async def test_the_state_directory_is_locked_while_a_robot_runs(gateway, run):
    robot = run.robot()
    await run.start(robot)
    with pytest.raises(StateDirLocked):
        await run.robot().serve()


async def test_stop_before_serve_and_twice_is_harmless(gateway, run):
    robot = run.robot()
    await robot.stop()
    serving = await run.start(robot)
    await robot.stop()
    await robot.stop()
    await serving
    assert not robot.connected


def test_options_are_checked():
    with pytest.raises(ValueError):
        Robot("r", fleet="amr", url="x:1", state_dir="/tmp/x", on_restart="skip")
    with pytest.raises(ValueError):
        Robot("r", fleet="amr", url="x:1", state_dir="/tmp/x", reconnect_min=2, reconnect_max=1)
    with pytest.raises(ValueError):
        Robot("", fleet="amr", url="x:1", state_dir="/tmp/x")
