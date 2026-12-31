"""Scenarios S1 to S9 of clients/README.md, against kin-robot-dev-server."""

import asyncio
import os
import signal
import sqlite3
import subprocess
import sys
from pathlib import Path

import pytest

from kin_robot import AuthenticationError, Robot, RobotRetired
from kin_robot._proto import robot_link_pb2 as pb
from kin_robot.store import db_path

from .conftest import FLEET, TOKEN, eventually

WORKER = Path(__file__).with_name("worker.py")
PROJECT = Path(__file__).resolve().parents[2]


class Robots:
    """Makes robots for a test, runs them, and stops them at its end."""

    def __init__(self, tmp_path, default_url):
        self.tmp_path = tmp_path
        self.default_url = default_url
        self.started = []

    def make(self, robot_id, url=None, token=TOKEN, **kw):
        kw.setdefault("state_dir", str(self.tmp_path / robot_id))
        kw.setdefault("reconnect_min", 0.1)
        kw.setdefault("reconnect_max", 0.5)
        kw.setdefault("resend_interval", 1.0)
        return Robot(robot_id, fleet=FLEET, url=url or self.default_url, token=token, tls=False, **kw)

    async def start(self, robot):
        serving = asyncio.ensure_future(robot.serve())
        self.started.append((robot, serving))
        await eventually(lambda: robot.connected or serving.done(), what="robot %s to connect" % robot.id)
        assert robot.connected, "robot %s did not connect" % robot.id
        return serving

    async def stop_all(self):
        for robot, serving in self.started:
            await robot.stop()
            await asyncio.gather(serving, return_exceptions=True)


@pytest.fixture
async def robots(dev_server, tmp_path):
    r = Robots(tmp_path, "127.0.0.1:%d" % dev_server.port)
    yield r
    await r.stop_all()


def record_sent(robot):
    """Records every message the robot queues for the server."""
    sent = []
    original = robot._send

    def send(message):
        sent.append(message)
        return original(message)

    robot._send = send
    return sent


class Worker:
    """tests/e2e/worker.py as a separate process, so the test can kill it with SIGKILL."""

    def __init__(self, tmp_path, robot_id, capability, url, mode):
        self.log = tmp_path / "runs.log"
        self.go = tmp_path / "go"
        self.state_dir = tmp_path / "state"
        self.robot_id = robot_id
        self.args = [sys.executable, str(WORKER), "--id", robot_id, "--capability", capability, "--url", url,
                     "--state-dir", str(self.state_dir), "--log", str(self.log), "--mode", mode,
                     "--go", str(self.go)]
        self.proc = None

    def start(self):
        env = dict(os.environ, KIN_ROBOT_TOKEN=TOKEN, PYTHONPATH=str(PROJECT))
        self.proc = subprocess.Popen(self.args, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def kill(self):
        """SIGKILL: the process gets no chance to write or send anything more."""
        self.proc.send_signal(signal.SIGKILL)
        self.proc.wait(timeout=10)

    def runs(self):
        return self.log.read_text().splitlines() if self.log.exists() else []

    def outbox_statuses(self):
        """The update statuses in the robot's outbox on disk, read from outside the process."""
        path = db_path(str(self.state_dir), self.robot_id)
        if not os.path.exists(path):
            return []
        db = sqlite3.connect("file:%s?mode=ro" % path, uri=True)
        try:
            return [r[0] for r in db.execute("SELECT status FROM outbox ORDER BY seq")]
        except sqlite3.OperationalError:
            return []
        finally:
            db.close()

    def stop(self):
        if self.proc is not None and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self.proc.kill()


async def test_s1_a_task_is_assigned_and_the_handler_returns(dev_server, robots, names):
    robot = robots.make(names["robot"])
    seen = {}

    @robot.task(names["capability"])
    async def inspect(task):
        seen.update(id=task.id, capability=task.capability, input=task.input, restarted=task.restarted)
        return {"temperature": 41}

    await robots.start(robot)
    instance = await dev_server.task(names["capability"], {"rack": 7})
    status, result = await dev_server.wait_finished(instance)

    assert status == "COMPLETED"
    assert result["data"] == {"temperature": 41}
    assert result["by"] == "robot:" + names["robot"]
    assert seen["capability"] == names["capability"] and seen["input"] == {"rack": 7}
    assert seen["restarted"] is False and seen["id"]
    await eventually(lambda: robot._store.outbox() == [], what="the DONE update to be acknowledged")


async def test_s2_the_handler_reports_progress_and_two_milestones(dev_server, robots, names):
    robot = robots.make(names["robot"])
    progress = []

    @robot.task(names["capability"])
    async def inspect(task):
        progress.append(await task.progress({"percent": 40}))
        await task.milestone({"stage": "at-rack"})
        await task.milestone({"stage": "scanned"})
        return {"temperature": 41}

    await robots.start(robot)
    instance = await dev_server.task(names["capability"])
    status, result = await dev_server.wait_finished(instance)

    assert status == "COMPLETED"
    assert [m["detail"] for m in result["milestones"]] == [{"stage": "at-rack"}, {"stage": "scanned"}]
    assert result["data"] == {"temperature": 41}
    assert progress == [True]


async def test_s3_the_robot_process_is_killed_while_the_handler_runs_then_started_again(dev_server, names, tmp_path):
    worker = Worker(tmp_path, names["robot"], names["capability"], "127.0.0.1:%d" % dev_server.port, "block-first")
    try:
        worker.start()
        await dev_server.wait_robot(names["robot"], online="true")
        instance = await dev_server.task(names["capability"])
        await eventually(lambda: worker.runs() == ["run restarted=False"], what="the first run of the handler")
        worker.kill()
        assert dev_server.finished(instance) is None

        worker.start()
        status, result = await dev_server.wait_finished(instance)
        assert status == "COMPLETED"
        assert result["data"] == {"restarted": True}
        assert worker.runs() == ["run restarted=False", "run restarted=True"]
        # The workflow completes once: no second "finished" line and no third run.
        await asyncio.sleep(1.5)
        assert dev_server.finished_count(instance) == 1
        assert worker.runs() == ["run restarted=False", "run restarted=True"]
    finally:
        worker.stop()


async def test_s4_the_link_is_cut_while_the_handler_runs_and_comes_back(dev_server, robots, names, proxy):
    robot = robots.make(names["robot"], url=proxy.url)
    runs = []
    finish = asyncio.Event()

    @robot.task(names["capability"])
    async def inspect(task):
        runs.append(task.restarted)
        await finish.wait()
        return {"finished": "while the link was down"}

    await robots.start(robot)
    instance = await dev_server.task(names["capability"])
    await eventually(lambda: runs == [False], what="the handler to start")

    await proxy.cut()
    await eventually(lambda: not robot.connected, what="the robot to see the link go down")
    finish.set()
    await eventually(lambda: [e.status for e in robot._store.outbox()] == [pb.TaskUpdate.DONE],
                     what="the DONE update in the outbox")
    await asyncio.sleep(1.0)
    assert dev_server.finished(instance) is None, "the result arrived while the link was cut"
    assert not robot.connected

    await proxy.restore()
    status, result = await dev_server.wait_finished(instance)
    assert status == "COMPLETED"
    assert result["data"] == {"finished": "while the link was down"}
    await eventually(lambda: robot._store.outbox() == [], what="the DONE update to be acknowledged")
    assert runs == [False]
    assert dev_server.finished_count(instance) == 1


async def test_s5_the_link_is_cut_the_handler_finishes_and_the_process_is_killed(dev_server, names, tmp_path, proxy):
    worker = Worker(tmp_path, names["robot"], names["capability"], proxy.url, "wait-file")
    try:
        worker.start()
        await dev_server.wait_robot(names["robot"], online="true")
        instance = await dev_server.task(names["capability"])
        await eventually(lambda: worker.runs() == ["run restarted=False"], what="the handler to start")

        await proxy.cut()
        await dev_server.wait_robot(names["robot"], online="false")
        worker.go.write_text("go")
        await eventually(lambda: worker.outbox_statuses() == [pb.TaskUpdate.DONE],
                         what="the DONE update in the outbox on disk")
        worker.kill()
        assert dev_server.finished(instance) is None

        await proxy.restore()
        worker.go.unlink()   # a second run of the handler would now wait for ever
        worker.start()
        status, result = await dev_server.wait_finished(instance)
        assert status == "COMPLETED"
        assert result["data"] == {"finished": "while the link was down"}
        await eventually(lambda: worker.outbox_statuses() == [], what="the outbox on disk to empty")
        assert worker.runs() == ["run restarted=False"]
        assert dev_server.finished_count(instance) == 1
    finally:
        worker.stop()


async def test_s6_the_server_pauses_and_resumes_the_robot(dev_server, robots, names):
    robot = robots.make(names["robot"])
    calls = []

    @robot.on_pause
    async def hold():
        calls.append("pause")

    @robot.on_resume
    async def go():
        calls.append("resume")

    await robots.start(robot)
    await dev_server.control("pause", names["robot"])
    await eventually(lambda: calls == ["pause"], what="the pause callback")
    assert robot.paused
    assert (await dev_server.wait_robot(names["robot"], paused="true"))["online"] == "true"

    await dev_server.control("resume", names["robot"])
    await eventually(lambda: calls == ["pause", "resume"], what="the resume callback")
    assert not robot.paused
    await dev_server.wait_robot(names["robot"], paused="false")
    # The server sends a command again until it is acknowledged; the callbacks still ran once each.
    await asyncio.sleep(1.0)
    assert calls == ["pause", "resume"]


async def test_s7_the_token_is_wrong(dev_server, robots, names, proxy):
    robot = robots.make(names["robot"], url=proxy.url, token="not-the-token")
    with pytest.raises(AuthenticationError) as raised:
        await asyncio.wait_for(robot.serve(), 15)
    assert raised.value.code == "UNAUTHENTICATED"
    # With reconnect_min=0.1 a client that tried again would have done so several times by now.
    await asyncio.sleep(1.5)
    assert proxy.accepted == 1
    assert names["robot"] not in await dev_server.robots()


async def test_s8_an_ordinary_error_on_robot_a_while_robot_b_is_free(dev_server, robots, names):
    a = robots.make(names["robot"] + "-a")
    b = robots.make(names["robot"] + "-b")
    sent_by_a = record_sent(a)
    runs = []
    b_is_ready = asyncio.Event()

    @a.task(names["capability"])
    async def broken(task):
        runs.append("a")
        await b_is_ready.wait()
        raise RuntimeError("wheel stuck")

    @b.task(names["capability"])
    async def works(task):
        runs.append("b")
        return {"done_by": "b"}

    # Only A is connected when the task starts, so A gets it. B connects before A fails.
    await robots.start(a)
    instance = await dev_server.task(names["capability"])
    await eventually(lambda: runs == ["a"], what="robot A to get the task")
    await robots.start(b)
    b_is_ready.set()

    status, result = await dev_server.wait_finished(instance)
    assert status == "COMPLETED"
    assert result["data"] == {"done_by": "b"}
    assert result["by"] == "robot:" + b.id
    final = [m.task_update for m in sent_by_a if m.WhichOneof("body") == "task_update"]
    assert [u.status for u in final] == [pb.TaskUpdate.FAULT]
    assert "wheel stuck" in final[0].detail_json
    assert runs == ["a", "b"]


async def test_s9_the_robot_is_retired_while_its_handler_runs(dev_server, robots, names, proxy):
    robot = robots.make(names["robot"], url=proxy.url)
    sent = record_sent(robot)
    events = []

    @robot.task(names["capability"])
    async def inspect(task):
        events.append("started")
        try:
            await asyncio.sleep(120)
        except asyncio.CancelledError:
            events.append("cancelled")
            raise
        return {"never": "sent"}

    serving = await robots.start(robot)
    await dev_server.task(names["capability"])
    await eventually(lambda: events == ["started"], what="the handler to start")

    await dev_server.control("retire", names["robot"])
    await eventually(lambda: events == ["started", "cancelled"], what="the handler to be cancelled")
    await asyncio.sleep(1.0)
    assert [m.task_update for m in sent if m.WhichOneof("body") == "task_update"] == []
    assert robot._store.outbox() == [] and robot._store.held_task_ids() == []

    # The dev server leaves the open stream of a retired robot as it is. The refusal comes at the next
    # connect: cut the link and the client stops with RobotRetired.
    await proxy.cut()
    await proxy.restore()
    with pytest.raises(RobotRetired):
        await asyncio.wait_for(serving, 15)
    assert [m.task_update for m in sent if m.WhichOneof("body") == "task_update"] == []
