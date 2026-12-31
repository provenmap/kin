"""The robot client: one ``Robot`` holds the stream to the server, the handlers and the state on disk."""

import asyncio
import inspect
import json
import logging
import random
import signal
import threading
import uuid
from typing import Any, Awaitable, Callable, Dict, Iterable, List, Optional, Sequence, Tuple, Union

import grpc

from . import __version__
from ._proto import robot_link_pb2 as pb
from ._proto import robot_link_pb2_grpc as pb_grpc
from .errors import (AuthenticationError, ConnectionRefused, FleetNotFound, KinRobotError, RobotRetired,
                     TaskFailed)
from .store import FINISHED, RUNNING, OutboxEntry, Store, TaskRecord

log = logging.getLogger("kin_robot")

_PERMANENT = {
    grpc.StatusCode.UNAUTHENTICATED: AuthenticationError,
    grpc.StatusCode.PERMISSION_DENIED: RobotRetired,
    grpc.StatusCode.NOT_FOUND: FleetNotFound,
}

_PROGRESS = pb.TaskUpdate.PROGRESS
_DONE = pb.TaskUpdate.DONE
_FAILED = pb.TaskUpdate.FAILED
_FAULT = pb.TaskUpdate.FAULT
_MILESTONE = pb.TaskUpdate.MILESTONE


class Task:
    """One assigned task, as an ``async def`` handler sees it."""

    def __init__(self, robot: "Robot", record: TaskRecord, input: Any, restarted: bool):
        self._robot = robot
        #: The server's task id.
        self.id: str = record.task_id
        #: The idempotency key of the ``ASSIGN`` command. One key is run once.
        self.key: str = record.key
        self.capability: str = record.capability
        #: The task's input, parsed from JSON. ``{}`` when the server sent none.
        self.input: Any = input
        #: True when the handler ran before for this task and the process stopped before it finished.
        self.restarted: bool = restarted
        self._cancelled = threading.Event()

    @property
    def cancelled(self) -> bool:
        """True once the server cancelled the task. A plain (non-async) handler should read this and
        return; an ``async def`` handler gets ``asyncio.CancelledError`` at its next ``await``."""
        return self._cancelled.is_set()

    @property
    def paused(self) -> bool:
        """True between a ``PAUSE`` and the next ``RESUME``."""
        return self._robot.paused

    async def progress(self, detail: Any = None) -> bool:
        """Sends ``PROGRESS`` once if the link is up; drops it otherwise. Returns whether it was sent."""
        return self._robot._progress(self, detail)

    async def milestone(self, detail: Any = None) -> None:
        """Writes ``MILESTONE`` to the outbox on disk, then sends it. It is sent again until the server
        acknowledges it. Returns once it is on disk, not once it is acknowledged."""
        self._robot._milestone(self, detail)

    async def wait_if_paused(self) -> None:
        """Returns at once if the robot is not paused; otherwise waits for ``RESUME``."""
        await self._robot._resumed.wait()


class BlockingTask:
    """The same task for a plain (non-async) handler, which runs in a thread. The methods block."""

    def __init__(self, task: Task, loop: asyncio.AbstractEventLoop):
        self._task = task
        self._loop = loop
        self.id = task.id
        self.key = task.key
        self.capability = task.capability
        self.input = task.input
        self.restarted = task.restarted

    @property
    def cancelled(self) -> bool:
        return self._task.cancelled

    @property
    def paused(self) -> bool:
        return self._task.paused

    def progress(self, detail: Any = None) -> bool:
        return asyncio.run_coroutine_threadsafe(self._task.progress(detail), self._loop).result()

    def milestone(self, detail: Any = None) -> None:
        asyncio.run_coroutine_threadsafe(self._task.milestone(detail), self._loop).result()

    def wait_if_paused(self, poll: float = 0.1) -> None:
        """Waits for ``RESUME``. Returns early if the task is cancelled; read ``cancelled`` after it."""
        while self._task.paused and not self._task.cancelled:
            self._task._cancelled.wait(poll)


Handler = Callable[[Any], Any]
Callback = Callable[[], Any]


class Robot:
    """A robot's connection to a Kin runtime's ``RobotGateway``.

    Register handlers with ``@robot.task(capability)``, then call ``run()`` (blocking) or
    ``await serve()`` inside a running event loop.
    """

    def __init__(self, robot_id: str, *, fleet: str, url: str, state_dir: str, token: Optional[str] = None,
                 capabilities: Iterable[str] = (), location: str = "", tls: bool = True,
                 root_certificates: Union[bytes, str, None] = None, on_restart: str = "rerun",
                 reconnect_min: float = 0.5, reconnect_max: float = 30.0, resend_interval: float = 5.0,
                 channel_options: Optional[Sequence[Tuple[str, Any]]] = None):
        if not robot_id:
            raise ValueError("robot_id is required")
        if on_restart not in ("rerun", "fault"):
            raise ValueError("on_restart must be 'rerun' or 'fault'")
        if reconnect_min <= 0 or reconnect_max < reconnect_min:
            raise ValueError("need 0 < reconnect_min <= reconnect_max")
        if resend_interval <= 0:
            raise ValueError("resend_interval must be above 0")
        self.id = robot_id
        self.fleet = fleet
        self.url = url
        self.location = location or ""
        self.state_dir = state_dir
        self._token = token
        self._tls = tls
        self._root_certificates = root_certificates
        self._on_restart = on_restart
        self._reconnect_min = reconnect_min
        self._reconnect_max = reconnect_max
        self._resend_interval = resend_interval
        self._channel_options = list(channel_options or [])
        self._capabilities: List[str] = []
        for c in capabilities:
            self._add_capability(c)
        self._handlers: Dict[str, Handler] = {}
        self._pause_callbacks: List[Callback] = []
        self._resume_callbacks: List[Callback] = []

        self._report: Optional[str] = None
        self._report_lock = threading.Lock()

        # Set while serve() runs.
        self._loop: Optional[asyncio.AbstractEventLoop] = None
        self._store: Optional[Store] = None
        self._stopping: Optional[asyncio.Event] = None
        self._finished: Optional[asyncio.Event] = None
        self._resumed = asyncio.Event()
        self._resumed.set()
        self._paused = False
        self._out: Optional["asyncio.Queue[pb.RobotMessage]"] = None
        self._welcomed = False
        self._running: Dict[str, "asyncio.Task[None]"] = {}
        self._tasks: Dict[str, Task] = {}
        self._background: "set[asyncio.Future[Any]]" = set()

    # ---- registration ----

    @property
    def capabilities(self) -> List[str]:
        """What ``Hello.capabilities`` will carry: the ``capabilities`` option plus every handler's."""
        return list(self._capabilities)

    def _add_capability(self, capability: str) -> None:
        if capability not in self._capabilities:
            self._capabilities.append(capability)

    def task(self, capability: str) -> Callable[[Handler], Handler]:
        """Decorator: registers the handler for a capability and adds the capability to the robot's.

        The handler takes one argument, the task. An ``async def`` handler gets a ``Task`` and runs on
        the event loop. A plain function gets a ``BlockingTask`` and runs in a thread.
        """
        def register(fn: Handler) -> Handler:
            self._handlers[capability] = fn
            self._add_capability(capability)
            return fn
        return register

    def on_pause(self, fn: Callback) -> Callback:
        """Decorator: ``fn()`` is called when a ``PAUSE`` changes the robot from running to paused."""
        self._pause_callbacks.append(fn)
        return fn

    def on_resume(self, fn: Callback) -> Callback:
        """Decorator: ``fn()`` is called when a ``RESUME`` changes the robot from paused to running."""
        self._resume_callbacks.append(fn)
        return fn

    # ---- state the application reads ----

    @property
    def paused(self) -> bool:
        """The pause state. Read from disk when ``serve()`` starts; False before that."""
        return self._paused

    @property
    def connected(self) -> bool:
        """True between a ``Welcome`` and the end of that stream."""
        return self._out is not None

    # ---- reports ----

    def report(self, state: Dict[str, Any]) -> None:
        """Sets the robot's current state. The latest one is sent as a ``Report`` if the link is up, and
        sent again after each reconnect. Reports are not kept on disk. May be called from any thread,
        before or while the robot runs."""
        text = json.dumps(state)
        with self._report_lock:
            self._report = text
        loop = self._loop
        if loop is None:
            return
        try:
            running = asyncio.get_running_loop()
        except RuntimeError:
            running = None
        if running is loop:
            self._send_report()
        else:
            try:
                loop.call_soon_threadsafe(self._send_report)
            except RuntimeError:
                pass  # the loop closed while the robot was stopping

    def _send_report(self) -> None:
        with self._report_lock:
            text = self._report
        if text is not None:
            self._send(pb.RobotMessage(report=pb.Report(report_json=text)))

    # ---- running ----

    def run(self) -> None:
        """Runs the robot until ``stop()`` is called, SIGINT or SIGTERM arrives, or the server refuses
        it for good (then a ``ConnectionRefused`` subclass is raised). Blocks; starts its own event loop."""
        async def main() -> None:
            loop = asyncio.get_running_loop()
            for sig in (signal.SIGINT, signal.SIGTERM):
                try:
                    loop.add_signal_handler(sig, lambda: asyncio.ensure_future(self.stop()))
                except (NotImplementedError, RuntimeError, ValueError):
                    pass  # not the main thread, or a platform without signal handlers on the loop
            await self.serve()
        asyncio.run(main())

    async def serve(self) -> None:
        """Connects and stays connected until ``stop()``. Raises ``AuthenticationError``,
        ``RobotRetired`` or ``FleetNotFound`` when the server refuses the robot for good."""
        if self._loop is not None:
            raise KinRobotError("This Robot is already running")
        self._loop = asyncio.get_running_loop()
        try:
            self._store = Store(self.state_dir, self.id)
        except BaseException:
            self._loop = None
            raise
        self._stopping = asyncio.Event()
        self._finished = asyncio.Event()
        self._paused = self._store.paused()
        self._resumed = asyncio.Event()
        if not self._paused:
            self._resumed.set()
        try:
            self._recover()
            await self._connect_loop()
        finally:
            await self._shutdown()

    async def stop(self) -> None:
        """Ends the stream and cancels the running handlers. Nothing is recorded for a handler cancelled
        this way: its task is still marked running on disk and is handled by ``on_restart`` at the next
        start. Returns once ``serve()`` has finished."""
        stopping, finished = self._stopping, self._finished
        if stopping is None or finished is None:
            return
        stopping.set()
        if asyncio.current_task() in self._running.values():
            return  # called from a handler: waiting here would wait for the caller itself
        await finished.wait()

    async def _shutdown(self) -> None:
        handlers = list(self._running.values())
        for t in handlers:
            t.cancel()
        pending = handlers + [f for f in self._background if not f.done()]
        for f in self._background:
            f.cancel()
        if pending:
            await asyncio.gather(*pending, return_exceptions=True)
        self._running.clear()
        self._tasks.clear()
        self._background.clear()
        self._out = None
        if self._store is not None:
            self._store.close()
            self._store = None
        self._loop = None
        finished, self._stopping, self._finished = self._finished, None, None
        if finished is not None:
            finished.set()

    def _recover(self) -> None:
        """Rule 9: a task that was running when the process stopped is run again, or faulted."""
        assert self._store is not None
        for rec in self._store.running():
            if self._on_restart == "fault":
                log.info("Task %s was running when the robot stopped: sending FAULT", rec.task_id)
                self._finish(rec.key, rec.task_id, _FAULT,
                             {"error": "the robot restarted while the task was running"})
            else:
                log.info("Task %s was running when the robot stopped: running it again", rec.task_id)
                self._start(rec, restarted=rec.runs > 0)

    # ---- the link ----

    async def _connect_loop(self) -> None:
        assert self._stopping is not None
        backoff = self._reconnect_min
        stop_wait = asyncio.ensure_future(self._stopping.wait())
        try:
            while not self._stopping.is_set():
                self._welcomed = False
                session = asyncio.ensure_future(self._session())
                await asyncio.wait({session, stop_wait}, return_when=asyncio.FIRST_COMPLETED)
                if not session.done():
                    session.cancel()
                    await asyncio.gather(session, return_exceptions=True)
                    break
                try:
                    session.result()
                    log.info("Robot %s: the server ended the stream", self.id)
                except grpc.aio.AioRpcError as e:
                    refused = _PERMANENT.get(e.code())
                    if refused is not None:
                        raise refused(e.code().name, e.details() or "") from None
                    log.info("Robot %s: the stream ended: %s %s", self.id, e.code().name, e.details())
                except Exception:
                    log.exception("Robot %s: the stream failed", self.id)
                if self._welcomed:
                    backoff = self._reconnect_min
                delay = backoff * random.uniform(0.8, 1.2)
                backoff = min(backoff * 2, self._reconnect_max)
                try:
                    await asyncio.wait_for(asyncio.shield(stop_wait), delay)
                except asyncio.TimeoutError:
                    pass
        finally:
            stop_wait.cancel()

    def _channel(self) -> grpc.aio.Channel:
        if not self._tls:
            return grpc.aio.insecure_channel(self.url, options=self._channel_options)
        roots = self._root_certificates
        if isinstance(roots, str):
            with open(roots, "rb") as f:
                roots = f.read()
        return grpc.aio.secure_channel(self.url, grpc.ssl_channel_credentials(root_certificates=roots),
                                       options=self._channel_options)

    async def _session(self) -> None:
        """One stream: Hello, Welcome, then commands and acknowledgements until it ends."""
        assert self._store is not None
        channel = self._channel()
        helpers: List["asyncio.Task[None]"] = []
        queue: "asyncio.Queue[pb.RobotMessage]" = asyncio.Queue()
        try:
            metadata = (("authorization", "Bearer " + self._token),) if self._token else None
            call = pb_grpc.RobotLinkStub(channel).Connect(metadata=metadata)
            try:
                await call.write(pb.RobotMessage(hello=pb.Hello(
                    robot_id=self.id, fleet=self.fleet, capabilities=self._capabilities,
                    location=self.location, client="kin-robot-python/" + __version__,
                    held_task_ids=self._store.held_task_ids(), paused=self._paused)))
                while True:
                    message = await call.read()
                    if message is grpc.aio.EOF:
                        break
                    body = message.WhichOneof("body")
                    if body == "welcome":
                        if self._out is queue:
                            continue
                        self._welcomed = True
                        self._out = queue
                        interval = message.welcome.heartbeat_interval_ms / 1000.0 or 1.0
                        helpers.append(asyncio.ensure_future(self._write_loop(call, queue)))
                        helpers.append(asyncio.ensure_future(self._heartbeat_loop(interval)))
                        helpers.append(asyncio.ensure_future(self._resend_loop()))
                        log.info("Robot %s: connected to %s", self.id, self.url)
                        self._send_outbox()
                        self._send_report()
                    elif body == "command":
                        self._on_command(message.command)
                    elif body == "update_ack":
                        self._store.ack(message.update_ack.update_id)
                code = await call.code()
                if code != grpc.StatusCode.OK:
                    raise grpc.aio.AioRpcError(code, await call.initial_metadata(),
                                               await call.trailing_metadata(), await call.details())
            finally:
                if self._out is queue:
                    self._out = None
                for h in helpers:
                    h.cancel()
                if helpers:
                    await asyncio.gather(*helpers, return_exceptions=True)
                call.cancel()
        finally:
            await channel.close()

    async def _write_loop(self, call: Any, queue: "asyncio.Queue[pb.RobotMessage]") -> None:
        # One writer for the stream, so messages go out in the order they were queued.
        try:
            while True:
                await call.write(await queue.get())
        except asyncio.CancelledError:
            raise
        except Exception as e:  # the stream is over; the read loop sees the same end
            log.debug("Robot %s: write failed: %r", self.id, e)

    async def _heartbeat_loop(self, interval: float) -> None:
        while True:
            await asyncio.sleep(interval)
            self._send(pb.RobotMessage(heartbeat=pb.Heartbeat()))

    async def _resend_loop(self) -> None:
        while True:
            await asyncio.sleep(self._resend_interval)
            self._send_outbox()

    def _send(self, message: pb.RobotMessage) -> bool:
        """Queues a message if the link is up. False, and the message is dropped, if it is not."""
        queue = self._out
        if queue is None:
            return False
        queue.put_nowait(message)
        return True

    def _send_update(self, entry: OutboxEntry) -> bool:
        return self._send(pb.RobotMessage(task_update=pb.TaskUpdate(
            update_id=entry.update_id, task_id=entry.task_id, status=entry.status,
            detail_json=entry.detail_json)))

    def _send_outbox(self) -> None:
        if self._store is None or self._out is None:
            return
        for entry in self._store.outbox():
            self._send_update(entry)

    # ---- commands ----

    def _on_command(self, c: pb.Command) -> None:
        # Rule 3: every command is acknowledged, a repeat included. The ack goes out after the command is
        # handled, so an ASSIGN is on disk first. If handling raises (a disk error), there is no ack and
        # the server sends the command again.
        try:
            if c.kind == pb.Command.ASSIGN:
                self._on_assign(c)
            elif c.kind == pb.Command.CANCEL:
                self._on_cancel(c)
            elif c.kind == pb.Command.PAUSE:
                self._set_paused(True)
            elif c.kind == pb.Command.RESUME:
                self._set_paused(False)
            else:
                log.warning("Robot %s: unknown command kind %s", self.id, c.kind)
        except Exception:
            log.exception("Robot %s: could not handle command %s; not acknowledged", self.id, c.idempotency_key)
            return
        self._send(pb.RobotMessage(command_ack=pb.CommandAck(idempotency_key=c.idempotency_key)))

    def _on_assign(self, c: pb.Command) -> None:
        assert self._store is not None
        rec = self._store.task(c.idempotency_key)
        if rec is None:
            dropped = self._store.add_task(c.idempotency_key, c.task_id, c.capability, c.input_json)
            if dropped:
                log.info("Task %s: dropped %d update(s) of an earlier attempt", c.task_id, len(dropped))
            rec = self._store.task(c.idempotency_key)
            assert rec is not None
            self._start(rec, restarted=False)
        elif rec.state == RUNNING:
            pass  # still at work on it
        elif rec.state == FINISHED:
            entry = self._store.requeue_final(c.idempotency_key)
            if entry is not None:
                self._send_update(entry)
        # A cancelled key is acknowledged and not run again.

    def _on_cancel(self, c: pb.Command) -> None:
        assert self._store is not None
        for key in self._store.cancel(c.task_id):
            task = self._tasks.pop(key, None)
            if task is not None:
                task._cancelled.set()
            running = self._running.pop(key, None)
            if running is not None:
                running.cancel()
            log.info("Task %s: cancelled by the server", c.task_id)

    def _set_paused(self, value: bool) -> None:
        assert self._store is not None
        if value == self._paused:
            return
        self._store.set_paused(value)
        self._paused = value
        if value:
            self._resumed.clear()
        else:
            self._resumed.set()
        for fn in (self._pause_callbacks if value else self._resume_callbacks):
            self._spawn(self._call(fn))

    async def _call(self, fn: Callback) -> None:
        try:
            if inspect.iscoroutinefunction(fn):
                await fn()
            else:
                assert self._loop is not None
                await self._loop.run_in_executor(None, fn)
        except asyncio.CancelledError:
            raise
        except Exception:
            log.exception("Robot %s: a pause or resume callback failed", self.id)

    def _spawn(self, coro: Awaitable[Any]) -> None:
        f = asyncio.ensure_future(coro)
        self._background.add(f)
        f.add_done_callback(self._background.discard)

    # ---- tasks ----

    def _start(self, rec: TaskRecord, restarted: bool) -> None:
        handler = self._handlers.get(rec.capability)
        if handler is None:
            self._finish(rec.key, rec.task_id, _FAULT,
                         {"error": "no handler for capability '%s' on this robot" % rec.capability})
            return
        try:
            input = json.loads(rec.input_json) if rec.input_json.strip() else {}
        except ValueError:
            self._finish(rec.key, rec.task_id, _FAULT, {"error": "the task's input is not JSON"})
            return
        task = Task(self, rec, input, restarted)
        self._tasks[rec.key] = task
        self._running[rec.key] = asyncio.ensure_future(self._run(handler, task))

    async def _run(self, handler: Handler, task: Task) -> None:
        assert self._store is not None and self._loop is not None
        me = asyncio.current_task()
        try:
            self._store.mark_run(task.key)
            if inspect.iscoroutinefunction(handler):
                result = await handler(task)
            else:
                result = await self._loop.run_in_executor(None, handler, BlockingTask(task, self._loop))
            status, detail = _DONE, result
        except asyncio.CancelledError:
            # Cancelled by the server (rule 7) or by stop(). Nothing is recorded and nothing is sent.
            raise
        except TaskFailed as e:
            status = _FAILED
            detail = {"error": e.detail} if isinstance(e.detail, str) else e.detail
        except Exception as e:
            log.exception("Task %s: the handler raised; sending FAULT", task.id)
            status, detail = _FAULT, {"error": "%s: %s" % (type(e).__name__, e)}
        finally:
            if self._running.get(task.key) is me:
                del self._running[task.key]
                self._tasks.pop(task.key, None)
        self._finish(task.key, task.id, status, detail)

    def _finish(self, key: str, task_id: str, status: int, detail: Any) -> None:
        """Rule 5: the final update is on disk before it is sent."""
        if self._store is None:
            return
        try:
            detail_json = "" if detail is None else json.dumps(detail)
        except (TypeError, ValueError) as e:
            log.error("Task %s: the handler's result is not JSON (%s); sending FAULT", task_id, e)
            status, detail_json = _FAULT, json.dumps({"error": "the handler's result is not JSON: %s" % e})
        entry = OutboxEntry(uuid.uuid4().hex, task_id, key, status, detail_json)
        if self._store.finish(key, entry.update_id, status, detail_json):
            self._send_update(entry)

    def _progress(self, task: Task, detail: Any) -> bool:
        if task.cancelled or self._tasks.get(task.key) is not task:
            return False
        return self._send(pb.RobotMessage(task_update=pb.TaskUpdate(
            update_id=uuid.uuid4().hex, task_id=task.id, status=_PROGRESS,
            detail_json="" if detail is None else json.dumps(detail))))

    def _milestone(self, task: Task, detail: Any) -> None:
        if self._store is None or task.cancelled:
            return
        entry = OutboxEntry(uuid.uuid4().hex, task.id, task.key, _MILESTONE,
                            "" if detail is None else json.dumps(detail))
        if self._store.add_update(entry.update_id, entry.task_id, entry.key, entry.status, entry.detail_json):
            self._send_update(entry)


__all__ = ["Robot", "Task", "BlockingTask"]
