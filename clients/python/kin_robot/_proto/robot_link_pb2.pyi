from google.protobuf.internal import containers as _containers
from google.protobuf.internal import enum_type_wrapper as _enum_type_wrapper
from google.protobuf import descriptor as _descriptor
from google.protobuf import message as _message
from collections.abc import Iterable as _Iterable, Mapping as _Mapping
from typing import ClassVar as _ClassVar, Optional as _Optional, Union as _Union

DESCRIPTOR: _descriptor.FileDescriptor

class RobotMessage(_message.Message):
    __slots__ = ("hello", "report", "task_update", "command_ack", "heartbeat")
    HELLO_FIELD_NUMBER: _ClassVar[int]
    REPORT_FIELD_NUMBER: _ClassVar[int]
    TASK_UPDATE_FIELD_NUMBER: _ClassVar[int]
    COMMAND_ACK_FIELD_NUMBER: _ClassVar[int]
    HEARTBEAT_FIELD_NUMBER: _ClassVar[int]
    hello: Hello
    report: Report
    task_update: TaskUpdate
    command_ack: CommandAck
    heartbeat: Heartbeat
    def __init__(self, hello: _Optional[_Union[Hello, _Mapping]] = ..., report: _Optional[_Union[Report, _Mapping]] = ..., task_update: _Optional[_Union[TaskUpdate, _Mapping]] = ..., command_ack: _Optional[_Union[CommandAck, _Mapping]] = ..., heartbeat: _Optional[_Union[Heartbeat, _Mapping]] = ...) -> None: ...

class Hello(_message.Message):
    __slots__ = ("robot_id", "fleet", "capabilities", "location", "client", "held_task_ids", "paused")
    ROBOT_ID_FIELD_NUMBER: _ClassVar[int]
    FLEET_FIELD_NUMBER: _ClassVar[int]
    CAPABILITIES_FIELD_NUMBER: _ClassVar[int]
    LOCATION_FIELD_NUMBER: _ClassVar[int]
    CLIENT_FIELD_NUMBER: _ClassVar[int]
    HELD_TASK_IDS_FIELD_NUMBER: _ClassVar[int]
    PAUSED_FIELD_NUMBER: _ClassVar[int]
    robot_id: str
    fleet: str
    capabilities: _containers.RepeatedScalarFieldContainer[str]
    location: str
    client: str
    held_task_ids: _containers.RepeatedScalarFieldContainer[str]
    paused: bool
    def __init__(self, robot_id: _Optional[str] = ..., fleet: _Optional[str] = ..., capabilities: _Optional[_Iterable[str]] = ..., location: _Optional[str] = ..., client: _Optional[str] = ..., held_task_ids: _Optional[_Iterable[str]] = ..., paused: _Optional[bool] = ...) -> None: ...

class Report(_message.Message):
    __slots__ = ("report_json",)
    REPORT_JSON_FIELD_NUMBER: _ClassVar[int]
    report_json: str
    def __init__(self, report_json: _Optional[str] = ...) -> None: ...

class TaskUpdate(_message.Message):
    __slots__ = ("update_id", "task_id", "status", "detail_json")
    class Status(int, metaclass=_enum_type_wrapper.EnumTypeWrapper):
        __slots__ = ()
        STATUS_UNSPECIFIED: _ClassVar[TaskUpdate.Status]
        PROGRESS: _ClassVar[TaskUpdate.Status]
        DONE: _ClassVar[TaskUpdate.Status]
        FAILED: _ClassVar[TaskUpdate.Status]
        FAULT: _ClassVar[TaskUpdate.Status]
        MILESTONE: _ClassVar[TaskUpdate.Status]
    STATUS_UNSPECIFIED: TaskUpdate.Status
    PROGRESS: TaskUpdate.Status
    DONE: TaskUpdate.Status
    FAILED: TaskUpdate.Status
    FAULT: TaskUpdate.Status
    MILESTONE: TaskUpdate.Status
    UPDATE_ID_FIELD_NUMBER: _ClassVar[int]
    TASK_ID_FIELD_NUMBER: _ClassVar[int]
    STATUS_FIELD_NUMBER: _ClassVar[int]
    DETAIL_JSON_FIELD_NUMBER: _ClassVar[int]
    update_id: str
    task_id: str
    status: TaskUpdate.Status
    detail_json: str
    def __init__(self, update_id: _Optional[str] = ..., task_id: _Optional[str] = ..., status: _Optional[_Union[TaskUpdate.Status, str]] = ..., detail_json: _Optional[str] = ...) -> None: ...

class CommandAck(_message.Message):
    __slots__ = ("idempotency_key",)
    IDEMPOTENCY_KEY_FIELD_NUMBER: _ClassVar[int]
    idempotency_key: str
    def __init__(self, idempotency_key: _Optional[str] = ...) -> None: ...

class Heartbeat(_message.Message):
    __slots__ = ()
    def __init__(self) -> None: ...

class ServerMessage(_message.Message):
    __slots__ = ("welcome", "command", "update_ack")
    WELCOME_FIELD_NUMBER: _ClassVar[int]
    COMMAND_FIELD_NUMBER: _ClassVar[int]
    UPDATE_ACK_FIELD_NUMBER: _ClassVar[int]
    welcome: Welcome
    command: Command
    update_ack: UpdateAck
    def __init__(self, welcome: _Optional[_Union[Welcome, _Mapping]] = ..., command: _Optional[_Union[Command, _Mapping]] = ..., update_ack: _Optional[_Union[UpdateAck, _Mapping]] = ...) -> None: ...

class Welcome(_message.Message):
    __slots__ = ("heartbeat_interval_ms",)
    HEARTBEAT_INTERVAL_MS_FIELD_NUMBER: _ClassVar[int]
    heartbeat_interval_ms: int
    def __init__(self, heartbeat_interval_ms: _Optional[int] = ...) -> None: ...

class Command(_message.Message):
    __slots__ = ("kind", "task_id", "idempotency_key", "capability", "input_json")
    class Kind(int, metaclass=_enum_type_wrapper.EnumTypeWrapper):
        __slots__ = ()
        KIND_UNSPECIFIED: _ClassVar[Command.Kind]
        ASSIGN: _ClassVar[Command.Kind]
        CANCEL: _ClassVar[Command.Kind]
        PAUSE: _ClassVar[Command.Kind]
        RESUME: _ClassVar[Command.Kind]
    KIND_UNSPECIFIED: Command.Kind
    ASSIGN: Command.Kind
    CANCEL: Command.Kind
    PAUSE: Command.Kind
    RESUME: Command.Kind
    KIND_FIELD_NUMBER: _ClassVar[int]
    TASK_ID_FIELD_NUMBER: _ClassVar[int]
    IDEMPOTENCY_KEY_FIELD_NUMBER: _ClassVar[int]
    CAPABILITY_FIELD_NUMBER: _ClassVar[int]
    INPUT_JSON_FIELD_NUMBER: _ClassVar[int]
    kind: Command.Kind
    task_id: str
    idempotency_key: str
    capability: str
    input_json: str
    def __init__(self, kind: _Optional[_Union[Command.Kind, str]] = ..., task_id: _Optional[str] = ..., idempotency_key: _Optional[str] = ..., capability: _Optional[str] = ..., input_json: _Optional[str] = ...) -> None: ...

class UpdateAck(_message.Message):
    __slots__ = ("update_id",)
    UPDATE_ID_FIELD_NUMBER: _ClassVar[int]
    update_id: str
    def __init__(self, update_id: _Optional[str] = ...) -> None: ...
