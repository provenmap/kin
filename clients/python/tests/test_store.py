import pytest

from kin_robot._proto import robot_link_pb2 as pb
from kin_robot.errors import StateDirLocked
from kin_robot.store import CANCELLED, FINISHED, RUNNING, Store

DONE = pb.TaskUpdate.DONE
FAULT = pb.TaskUpdate.FAULT
MILESTONE = pb.TaskUpdate.MILESTONE


@pytest.fixture
def store(tmp_path):
    s = Store(str(tmp_path), "amr-1")
    yield s
    s.close()


def reopen(store, tmp_path, **kw):
    store.close()
    return Store(str(tmp_path), "amr-1", **kw)


def test_a_task_and_its_final_update_survive_a_reopen(store, tmp_path):
    store.add_task("t1/a1", "t1", "move", '{"to":"rack-7"}')
    assert store.mark_run("t1/a1") == 1
    assert store.finish("t1/a1", "u1", DONE, '{"ok":true}')

    again = reopen(store, tmp_path)
    try:
        t = again.task("t1/a1")
        assert (t.state, t.runs, t.final_update_id, t.final_status, t.final_detail) == \
            (FINISHED, 1, "u1", DONE, '{"ok":true}')
        assert [(e.update_id, e.task_id, e.status, e.detail_json) for e in again.outbox()] == \
            [("u1", "t1", DONE, '{"ok":true}')]
        assert again.running() == []
    finally:
        again.close()


def test_a_running_task_is_listed_after_a_reopen(store, tmp_path):
    store.add_task("t1/a1", "t1", "move", "{}")
    again = reopen(store, tmp_path)
    try:
        assert [(t.key, t.state, t.runs) for t in again.running()] == [("t1/a1", RUNNING, 0)]
    finally:
        again.close()


def test_outbox_keeps_order_and_ack_removes(store):
    store.add_task("t1/a1", "t1", "move", "{}")
    assert store.add_update("m1", "t1", "t1/a1", MILESTONE, '{"stage":"a"}')
    assert store.add_update("m2", "t1", "t1/a1", MILESTONE, '{"stage":"b"}')
    assert store.finish("t1/a1", "u1", DONE, "")
    assert [e.update_id for e in store.outbox()] == ["m1", "m2", "u1"]
    assert store.ack("m2")
    assert not store.ack("m2")
    assert not store.ack("unknown")
    assert [e.update_id for e in store.outbox()] == ["m1", "u1"]


def test_held_task_ids_are_running_or_have_an_unacknowledged_final_update(store):
    store.add_task("t1/a1", "t1", "move", "{}")
    store.add_task("t2/a1", "t2", "move", "{}")
    store.finish("t2/a1", "u2", DONE, "")
    assert store.held_task_ids() == ["t1", "t2"]
    store.ack("u2")
    assert store.held_task_ids() == ["t1"]
    store.finish("t1/a1", "u1", FAULT, "")
    store.ack("u1")
    assert store.held_task_ids() == []


def test_finish_writes_nothing_for_a_cancelled_task(store):
    store.add_task("t1/a1", "t1", "move", "{}")
    store.add_update("m1", "t1", "t1/a1", MILESTONE, "{}")
    assert store.cancel("t1") == ["t1/a1"]
    assert store.outbox() == []
    assert not store.finish("t1/a1", "u1", DONE, "")
    assert not store.add_update("m2", "t1", "t1/a1", MILESTONE, "{}")
    assert store.outbox() == []
    assert store.task("t1/a1").state == CANCELLED
    assert store.held_task_ids() == []


def test_cancel_drops_the_final_update_of_a_finished_task(store):
    store.add_task("t1/a1", "t1", "move", "{}")
    store.finish("t1/a1", "u1", DONE, "")
    assert store.cancel("t1") == []
    assert store.outbox() == []
    assert store.task("t1/a1").state == FINISHED


def test_requeue_final_puts_the_recorded_update_back_once(store):
    store.add_task("t1/a1", "t1", "move", "{}")
    store.finish("t1/a1", "u1", DONE, '{"n":1}')
    store.ack("u1")
    assert store.outbox() == []
    entry = store.requeue_final("t1/a1")
    assert (entry.update_id, entry.status, entry.detail_json) == ("u1", DONE, '{"n":1}')
    store.requeue_final("t1/a1")
    assert [e.update_id for e in store.outbox()] == ["u1"]
    assert store.requeue_final("unknown") is None


def test_a_new_attempt_drops_updates_of_an_earlier_attempt_of_the_same_task(store):
    store.add_task("t1/a1", "t1", "move", "{}")
    store.finish("t1/a1", "u1", FAULT, "")
    assert store.add_task("t1/a2", "t1", "move", "{}") == ["u1"]
    assert store.outbox() == []


def test_the_last_finished_tasks_are_kept(store, tmp_path):
    small = reopen(store, tmp_path, keep_finished=3)
    try:
        for i in range(6):
            key = "t%d/a1" % i
            small.add_task(key, "t%d" % i, "move", "{}")
            small.finish(key, "u%d" % i, DONE, "")
            if i != 0:
                small.ack("u%d" % i)
        # t0 is older than the limit allows but its final update is not acknowledged, so it stays.
        assert small.task("t0/a1") is not None
        assert small.task("t1/a1") is None
        assert small.task("t2/a1") is None
        assert [small.task("t%d/a1" % i) is not None for i in (3, 4, 5)] == [True, True, True]
        small.add_task("run/a1", "run", "move", "{}")
        small.ack("u0")
        small.add_task("t9/a1", "t9", "move", "{}")
        small.finish("t9/a1", "u9", DONE, "")
        assert small.task("t0/a1") is None
        assert small.task("run/a1").state == RUNNING
    finally:
        small.close()


def test_the_default_limit_is_200(store):
    for i in range(205):
        key = "t%d/a1" % i
        store.add_task(key, "t%d" % i, "move", "{}")
        store.finish(key, "u%d" % i, DONE, "")
        store.ack("u%d" % i)
    assert store.task("t4/a1") is None
    assert store.task("t5/a1") is not None
    assert store.task("t204/a1") is not None


def test_pause_state_survives_a_reopen(store, tmp_path):
    assert store.paused() is False
    store.set_paused(True)
    again = reopen(store, tmp_path)
    try:
        assert again.paused() is True
        again.set_paused(False)
        assert again.paused() is False
    finally:
        again.close()


def test_a_second_store_on_the_same_robot_and_directory_is_refused(store, tmp_path):
    with pytest.raises(StateDirLocked):
        Store(str(tmp_path), "amr-1")
    other = Store(str(tmp_path), "amr-2")
    other.close()
