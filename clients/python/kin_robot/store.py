"""What the robot keeps on disk: the tasks by idempotency key, the outbox and the pause state.

One SQLite file per robot id in the state directory. Every method commits before it returns, so a
process killed after a call returns finds the change on its next start.
"""

import os
import re
import sqlite3
from dataclasses import dataclass
from typing import List, Optional

from .errors import StateDirLocked

try:  # POSIX only; without it the state directory is not locked.
    import fcntl
except ImportError:  # pragma: no cover
    fcntl = None  # type: ignore[assignment]

RUNNING = "running"
FINISHED = "finished"
CANCELLED = "cancelled"

#: How many tasks that are over (finished or cancelled) the store keeps, by default.
KEEP_FINISHED = 200

_SCHEMA = """
CREATE TABLE IF NOT EXISTS tasks (
    seq INTEGER PRIMARY KEY AUTOINCREMENT,
    key TEXT NOT NULL UNIQUE,
    task_id TEXT NOT NULL,
    capability TEXT NOT NULL,
    input_json TEXT NOT NULL,
    state TEXT NOT NULL,
    runs INTEGER NOT NULL DEFAULT 0,
    final_update_id TEXT,
    final_status INTEGER,
    final_detail TEXT,
    ended_seq INTEGER
);
CREATE TABLE IF NOT EXISTS outbox (
    seq INTEGER PRIMARY KEY AUTOINCREMENT,
    update_id TEXT NOT NULL UNIQUE,
    task_id TEXT NOT NULL,
    key TEXT NOT NULL,
    status INTEGER NOT NULL,
    detail_json TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT NOT NULL);
"""


@dataclass(frozen=True)
class TaskRecord:
    key: str
    task_id: str
    capability: str
    input_json: str
    state: str
    runs: int
    final_update_id: Optional[str]
    final_status: Optional[int]
    final_detail: Optional[str]


@dataclass(frozen=True)
class OutboxEntry:
    update_id: str
    task_id: str
    key: str
    status: int
    detail_json: str


def db_path(state_dir: str, robot_id: str) -> str:
    """The SQLite file for this robot id in this state directory."""
    safe = re.sub(r"[^A-Za-z0-9._-]", "_", robot_id)
    return os.path.join(state_dir, "kin-robot-%s.db" % safe)


class Store:
    """The robot's state on disk. Not thread-safe: the client uses it from its event loop only."""

    def __init__(self, state_dir: str, robot_id: str, keep_finished: int = KEEP_FINISHED):
        os.makedirs(state_dir, exist_ok=True)
        self.path = db_path(state_dir, robot_id)
        self._keep = keep_finished
        self._lock_file = None
        if fcntl is not None:
            self._lock_file = open(self.path + ".lock", "w")
            try:
                fcntl.flock(self._lock_file, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except OSError:
                self._lock_file.close()
                self._lock_file = None
                raise StateDirLocked("Another process holds %s.lock: one process per robot id and state "
                                     "directory" % self.path) from None
        self._db = sqlite3.connect(self.path, isolation_level=None)
        # FULL: a commit is on disk before the call returns, so it also survives a power cut.
        self._db.execute("PRAGMA synchronous=FULL")
        self._db.executescript(_SCHEMA)

    def close(self) -> None:
        if self._db is not None:
            self._db.close()
            self._db = None  # type: ignore[assignment]
        if self._lock_file is not None:
            self._lock_file.close()
            self._lock_file = None

    # ---- tasks ----

    _COLS = "key, task_id, capability, input_json, state, runs, final_update_id, final_status, final_detail"

    def task(self, key: str) -> Optional[TaskRecord]:
        row = self._db.execute("SELECT %s FROM tasks WHERE key = ?" % self._COLS, (key,)).fetchone()
        return TaskRecord(*row) if row else None

    def add_task(self, key: str, task_id: str, capability: str, input_json: str) -> List[str]:
        """Records a newly assigned task as running. An update still in the outbox for the same task id
        under another key belongs to an earlier attempt and is dropped; their update ids are returned."""
        with self._tx():
            stale = [r[0] for r in self._db.execute(
                "SELECT update_id FROM outbox WHERE task_id = ? AND key <> ?", (task_id, key))]
            self._db.execute("DELETE FROM outbox WHERE task_id = ? AND key <> ?", (task_id, key))
            self._db.execute(
                "INSERT INTO tasks (key, task_id, capability, input_json, state) VALUES (?, ?, ?, ?, ?)",
                (key, task_id, capability, input_json, RUNNING))
        return stale

    def mark_run(self, key: str) -> int:
        """Counts one start of the handler and returns the count so far."""
        with self._tx():
            self._db.execute("UPDATE tasks SET runs = runs + 1 WHERE key = ?", (key,))
        row = self._db.execute("SELECT runs FROM tasks WHERE key = ?", (key,)).fetchone()
        return row[0] if row else 0

    def running(self) -> List[TaskRecord]:
        rows = self._db.execute(
            "SELECT %s FROM tasks WHERE state = ? ORDER BY seq" % self._COLS, (RUNNING,)).fetchall()
        return [TaskRecord(*r) for r in rows]

    def finish(self, key: str, update_id: str, status: int, detail_json: str) -> bool:
        """Records the task's final update and puts it in the outbox, in one transaction.
        False, with nothing written, if the task is not running any more (it was cancelled)."""
        with self._tx():
            row = self._db.execute("SELECT task_id, state FROM tasks WHERE key = ?", (key,)).fetchone()
            if row is None or row[1] != RUNNING:
                return False
            self._db.execute(
                "UPDATE tasks SET state = ?, final_update_id = ?, final_status = ?, final_detail = ?, "
                "ended_seq = ? WHERE key = ?",
                (FINISHED, update_id, status, detail_json, self._next_ended(), key))
            self._db.execute(
                "INSERT INTO outbox (update_id, task_id, key, status, detail_json) VALUES (?, ?, ?, ?, ?)",
                (update_id, row[0], key, status, detail_json))
            self._trim()
        return True

    def requeue_final(self, key: str) -> Optional[OutboxEntry]:
        """Puts a finished task's recorded final update back in the outbox, if it is not there, and
        returns it. None if the task has no final update."""
        t = self.task(key)
        if t is None or t.state != FINISHED or t.final_update_id is None:
            return None
        with self._tx():
            self._db.execute(
                "INSERT OR IGNORE INTO outbox (update_id, task_id, key, status, detail_json) "
                "VALUES (?, ?, ?, ?, ?)",
                (t.final_update_id, t.task_id, key, t.final_status, t.final_detail or ""))
        return OutboxEntry(t.final_update_id, t.task_id, key, int(t.final_status or 0), t.final_detail or "")

    def cancel(self, task_id: str) -> List[str]:
        """Marks every running task with this task id cancelled and drops every update held for the
        task id. Returns the keys that were running. The keys stay known, so an ``ASSIGN`` sent again for
        one of them does not start the task again."""
        with self._tx():
            keys = [r[0] for r in self._db.execute(
                "SELECT key FROM tasks WHERE task_id = ? AND state = ?", (task_id, RUNNING))]
            for key in keys:
                self._db.execute("UPDATE tasks SET state = ?, ended_seq = ? WHERE key = ?",
                                 (CANCELLED, self._next_ended(), key))
            self._db.execute("DELETE FROM outbox WHERE task_id = ?", (task_id,))
            self._trim()
        return keys

    def held_task_ids(self) -> List[str]:
        """The task ids for ``Hello.held_task_ids``: running, or with a final update not acknowledged."""
        rows = self._db.execute(
            "SELECT task_id FROM tasks WHERE state = ? "
            "UNION SELECT o.task_id FROM outbox o JOIN tasks t ON t.final_update_id = o.update_id",
            (RUNNING,)).fetchall()
        return sorted(r[0] for r in rows)

    def _next_ended(self) -> int:
        row = self._db.execute("SELECT COALESCE(MAX(ended_seq), 0) + 1 FROM tasks").fetchone()
        return row[0]

    def _trim(self) -> None:
        # Keeps the newest tasks that are over. One whose final update is still in the outbox stays.
        self._db.execute(
            "DELETE FROM tasks WHERE state <> ? "
            "AND key NOT IN (SELECT key FROM tasks WHERE state <> ? ORDER BY ended_seq DESC LIMIT ?) "
            "AND key NOT IN (SELECT key FROM outbox)",
            (RUNNING, RUNNING, self._keep))

    # ---- outbox ----

    def add_update(self, update_id: str, task_id: str, key: str, status: int, detail_json: str) -> bool:
        """Puts an update (a milestone) in the outbox. False if the task is not running any more."""
        with self._tx():
            row = self._db.execute("SELECT state FROM tasks WHERE key = ?", (key,)).fetchone()
            if row is None or row[0] != RUNNING:
                return False
            self._db.execute(
                "INSERT INTO outbox (update_id, task_id, key, status, detail_json) VALUES (?, ?, ?, ?, ?)",
                (update_id, task_id, key, status, detail_json))
        return True

    def outbox(self) -> List[OutboxEntry]:
        """Every update not yet acknowledged, oldest first."""
        rows = self._db.execute(
            "SELECT update_id, task_id, key, status, detail_json FROM outbox ORDER BY seq").fetchall()
        return [OutboxEntry(*r) for r in rows]

    def ack(self, update_id: str) -> bool:
        """Removes an acknowledged update. False if it was not in the outbox."""
        with self._tx():
            cur = self._db.execute("DELETE FROM outbox WHERE update_id = ?", (update_id,))
        return cur.rowcount > 0

    # ---- pause state ----

    def paused(self) -> bool:
        row = self._db.execute("SELECT v FROM kv WHERE k = 'paused'").fetchone()
        return bool(row) and row[0] == "1"

    def set_paused(self, value: bool) -> None:
        with self._tx():
            self._db.execute("INSERT OR REPLACE INTO kv (k, v) VALUES ('paused', ?)", ("1" if value else "0",))

    # ---- helpers ----

    def _tx(self) -> "_Tx":
        return _Tx(self._db)


class _Tx:
    def __init__(self, db: sqlite3.Connection):
        self._db = db

    def __enter__(self) -> None:
        self._db.execute("BEGIN IMMEDIATE")

    def __exit__(self, exc_type, exc, tb) -> None:
        self._db.execute("ROLLBACK" if exc_type else "COMMIT")
