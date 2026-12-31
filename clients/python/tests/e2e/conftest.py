"""Fixtures for the end-to-end tests: one kin-robot-dev-server for the session, and a TCP proxy."""

import asyncio
import itertools
import json
import os
import subprocess
import threading
import time
import uuid
from pathlib import Path
from typing import Callable, Dict, List, Optional, Tuple

import pytest

REPO = Path(__file__).resolve().parents[4]
DEV_SERVER = REPO / "kin/robot-testkit/build/install/kin-robot-dev-server/bin/kin-robot-dev-server"
DEFAULT_JAVA_HOME = "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home"
# Not a secret: the dev server is started with this value and accepts only it.
TOKEN = "e2e-" + uuid.uuid4().hex[:8]
FLEET = "amr"


class DevServer:
    """Drives kin-robot-dev-server through its stdin commands and reads its stdout lines."""

    def __init__(self) -> None:
        env = dict(os.environ)
        if "JAVA_HOME" not in env and os.path.isdir(DEFAULT_JAVA_HOME):
            env["JAVA_HOME"] = DEFAULT_JAVA_HOME
        self.proc = subprocess.Popen(
            [str(DEV_SERVER), "--port", "0", "--token", TOKEN, "--heartbeat-ms", "300"],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, env=env)
        self.lines: List[str] = []
        self._lock = threading.Lock()
        threading.Thread(target=self._read, daemon=True).start()
        line = self._wait_blocking(lambda l: l.startswith("ready "), 60)
        self.port = int(line.split()[1])

    def _read(self) -> None:
        assert self.proc.stdout is not None
        for line in self.proc.stdout:
            with self._lock:
                self.lines.append(line.rstrip("\n"))

    def _find(self, pred: Callable[[str], bool], start: int = 0) -> Optional[Tuple[int, str]]:
        with self._lock:
            for i in range(start, len(self.lines)):
                if pred(self.lines[i]):
                    return i, self.lines[i]
        return None

    def _wait_blocking(self, pred: Callable[[str], bool], timeout: float) -> str:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            found = self._find(pred)
            if found:
                return found[1]
            if self.proc.poll() is not None:
                raise RuntimeError("The dev server exited with %s" % self.proc.returncode)
            time.sleep(0.05)
        raise TimeoutError("The dev server did not print the expected line")

    def send(self, command: str) -> int:
        """Writes one command line and returns the number of stdout lines seen before it."""
        with self._lock:
            mark = len(self.lines)
        assert self.proc.stdin is not None
        self.proc.stdin.write(command + "\n")
        self.proc.stdin.flush()
        return mark

    async def wait_line(self, pred: Callable[[str], bool], timeout: float = 20, start: int = 0) -> str:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            found = self._find(pred, start)
            if found:
                return found[1]
            await asyncio.sleep(0.02)
        with self._lock:
            tail = self.lines[-10:]
        raise AssertionError("The dev server did not print the expected line. Last lines: %r" % tail)

    async def task(self, capability: str, input: Optional[dict] = None) -> str:
        """Starts a workflow with one task node for this capability and returns the instance id."""
        mark = self.send("task %s %s" % (capability, json.dumps(input or {}, separators=(",", ":"))))
        line = await self.wait_line(
            lambda l: l.startswith("started dev-%s-" % capability) or l.startswith("error "), start=mark)
        assert line.startswith("started "), line
        return line.split()[1]

    def finished(self, instance: str) -> Optional[Tuple[str, object]]:
        found = self._find(lambda l: l.startswith("finished %s " % instance))
        if not found:
            return None
        _, _, status, result = found[1].split(" ", 3)
        return status, json.loads(result)

    def finished_count(self, instance: str) -> int:
        with self._lock:
            return sum(1 for l in self.lines if l.startswith("finished %s " % instance))

    async def wait_finished(self, instance: str, timeout: float = 30) -> Tuple[str, object]:
        await self.wait_line(lambda l: l.startswith("finished %s " % instance), timeout)
        result = self.finished(instance)
        assert result is not None
        return result

    async def robots(self) -> Dict[str, Dict[str, str]]:
        mark = self.send("robots")
        await self.wait_line(lambda l: l == "end", start=mark)
        out: Dict[str, Dict[str, str]] = {}
        with self._lock:
            lines = self.lines[mark:]
        for line in lines:
            if line == "end":
                break
            if line.startswith("robot "):
                parts = line.split()
                out[parts[1]] = dict(p.split("=", 1) for p in parts[2:])
        return out

    async def wait_robot(self, robot_id: str, timeout: float = 15, **expected: str) -> Dict[str, str]:
        deadline = time.monotonic() + timeout
        seen: Dict[str, str] = {}
        while time.monotonic() < deadline:
            seen = (await self.robots()).get(robot_id, {})
            if seen and all(seen.get(k) == v for k, v in expected.items()):
                return seen
            await asyncio.sleep(0.1)
        raise AssertionError("Robot %s: wanted %r, the server shows %r" % (robot_id, expected, seen))

    async def control(self, verb: str, robot_id: str) -> None:
        """pause, resume or retire."""
        mark = self.send("%s %s" % (verb, robot_id))
        past = {"pause": "paused", "resume": "resumed", "retire": "retired"}[verb]
        line = await self.wait_line(lambda l: l == "%s %s" % (past, robot_id) or l.startswith("error "), start=mark)
        assert not line.startswith("error "), line

    def close(self) -> None:
        try:
            assert self.proc.stdin is not None
            self.proc.stdin.write("quit\n")
            self.proc.stdin.flush()
            self.proc.wait(timeout=15)
        except Exception:
            self.proc.kill()


class Proxy:
    """A TCP proxy between a robot and the dev server. ``cut()`` closes every connection and stops
    accepting; ``restore()`` accepts again on the same port."""

    def __init__(self, target_port: int):
        self.target_port = target_port
        self.port = 0
        self.accepted = 0
        self._server: Optional[asyncio.AbstractServer] = None
        self._writers: "set[asyncio.StreamWriter]" = set()
        self._pumps: "set[asyncio.Task]" = set()

    @property
    def url(self) -> str:
        return "127.0.0.1:%d" % self.port

    async def start(self) -> "Proxy":
        self._server = await asyncio.start_server(self._accept, "127.0.0.1", self.port)
        self.port = self._server.sockets[0].getsockname()[1]
        return self

    restore = start

    async def _accept(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        self.accepted += 1
        try:
            up_reader, up_writer = await asyncio.open_connection("127.0.0.1", self.target_port)
        except OSError:
            writer.close()
            return
        self._writers.update((writer, up_writer))
        for r, w in ((reader, up_writer), (up_reader, writer)):
            t = asyncio.ensure_future(self._pump(r, w))
            self._pumps.add(t)
            t.add_done_callback(self._pumps.discard)

    async def _pump(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            while True:
                data = await reader.read(65536)
                if not data:
                    break
                writer.write(data)
                await writer.drain()
        except (OSError, asyncio.CancelledError):
            pass
        finally:
            writer.close()

    async def cut(self) -> None:
        if self._server is not None:
            self._server.close()
            self._server = None
        for t in list(self._pumps):
            t.cancel()
        for w in list(self._writers):
            w.transport.abort()
        self._writers.clear()
        await asyncio.sleep(0)

    close = cut


@pytest.fixture(scope="session")
def dev_server():
    if not DEV_SERVER.exists():
        pytest.skip("The dev server is not installed at %s. Run ./gradlew :kin-robot-testkit:installDist "
                    "in the repository root." % DEV_SERVER)
    server = DevServer()
    yield server
    server.close()


_seq = itertools.count(1)


@pytest.fixture
def names():
    """A robot id prefix and a capability no other test uses."""
    n = "%s-%d" % (uuid.uuid4().hex[:6], next(_seq))
    return {"robot": "py-" + n, "capability": "cap-" + n}


@pytest.fixture
async def proxy(dev_server):
    p = await Proxy(dev_server.port).start()
    yield p
    await p.close()


async def eventually(pred: Callable[[], bool], timeout: float = 15, what: str = "condition") -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if pred():
            return
        await asyncio.sleep(0.02)
    raise AssertionError("Timed out waiting for " + what)
