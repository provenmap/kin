"""A RobotLink server in Python for the unit tests. The test scripts what it sends."""

import asyncio
from typing import List, Optional

import grpc

from kin_robot._proto import robot_link_pb2 as pb
from kin_robot._proto import robot_link_pb2_grpc as pb_grpc


class FakeGateway(pb_grpc.RobotLinkServicer):
    def __init__(self) -> None:
        self.received: List[pb.RobotMessage] = []
        self.hellos: List[pb.Hello] = []
        self.ack_updates = True
        #: Set to a grpc.StatusCode to refuse every Hello with it.
        self.refuse: Optional[grpc.StatusCode] = None
        self.connects = 0
        self._out: Optional[asyncio.Queue] = None
        self._server: Optional[grpc.aio.Server] = None
        self.port = 0

    async def start(self) -> "FakeGateway":
        self._server = grpc.aio.server()
        pb_grpc.add_RobotLinkServicer_to_server(self, self._server)
        self.port = self._server.add_insecure_port("127.0.0.1:0")
        await self._server.start()
        return self

    async def stop(self) -> None:
        if self._server is not None:
            await self._server.stop(0)

    @property
    def url(self) -> str:
        return "127.0.0.1:%d" % self.port

    async def Connect(self, request_iterator, context):
        self.connects += 1
        out: asyncio.Queue = asyncio.Queue()

        async def read() -> None:
            async for m in request_iterator:
                self.received.append(m)
                body = m.WhichOneof("body")
                if body == "hello":
                    self.hellos.append(m.hello)
                    if self.refuse is not None:
                        await out.put(self.refuse)
                    else:
                        self._out = out
                        await out.put(pb.ServerMessage(welcome=pb.Welcome(heartbeat_interval_ms=50)))
                elif body == "task_update" and self.ack_updates:
                    await out.put(pb.ServerMessage(update_ack=pb.UpdateAck(update_id=m.task_update.update_id)))

        reader = asyncio.ensure_future(read())
        try:
            while True:
                m = await out.get()
                if m is None:
                    return
                if isinstance(m, grpc.StatusCode):
                    await context.abort(m, "refused by the test")
                yield m
        finally:
            reader.cancel()
            if self._out is out:
                self._out = None

    # ---- what the test does ----

    def command(self, kind: int, task_id: str = "", key: str = "", capability: str = "", input_json: str = "") -> None:
        assert self._out is not None, "no robot is connected"
        self._out.put_nowait(pb.ServerMessage(command=pb.Command(
            kind=kind, task_id=task_id, idempotency_key=key, capability=capability, input_json=input_json)))

    def assign(self, task_id: str, key: str, capability: str, input_json: str = "{}") -> None:
        self.command(pb.Command.ASSIGN, task_id, key, capability, input_json)

    def ack(self, update_id: str) -> None:
        assert self._out is not None
        self._out.put_nowait(pb.ServerMessage(update_ack=pb.UpdateAck(update_id=update_id)))

    def drop(self) -> None:
        """Ends the current stream; the robot connects again."""
        if self._out is not None:
            self._out.put_nowait(None)

    # ---- what the test reads ----

    def updates(self, status: Optional[int] = None) -> List[pb.TaskUpdate]:
        return [m.task_update for m in self.received if m.WhichOneof("body") == "task_update"
                and (status is None or m.task_update.status == status)]

    def command_acks(self) -> List[str]:
        return [m.command_ack.idempotency_key for m in self.received if m.WhichOneof("body") == "command_ack"]

    def reports(self) -> List[str]:
        return [m.report.report_json for m in self.received if m.WhichOneof("body") == "report"]

    def heartbeats(self) -> int:
        return sum(1 for m in self.received if m.WhichOneof("body") == "heartbeat")
