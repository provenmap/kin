//! What the robot keeps on disk: the tasks by idempotency key, the outbox and the pause state.
//!
//! Everything is in one file, `state.json`, in the state directory. A change is written to `state.json.tmp`, synced
//! and renamed over `state.json`, so the file is always one whole state: the one before the change or the one after.
//! A change that cannot be written is not applied in memory either.

use std::collections::BTreeMap;
use std::fs::{self, File};
use std::io::{self, Write};
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use serde_json::Value;

/// How many finished and cancelled tasks are kept, so a command seen again is recognised.
pub(crate) const KEEP_FINISHED: usize = 200;
/// How many pause and resume keys are kept.
const KEEP_CONTROL_KEYS: usize = 32;

const FILE: &str = "state.json";
const TEMP: &str = "state.json.tmp";
const VERSION: u32 = 1;

/// The statuses that are kept until acknowledged. `PROGRESS` never reaches the store.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub(crate) enum Status {
    Milestone,
    Done,
    Failed,
    Fault,
}

impl Status {
    fn is_final(self) -> bool {
        self != Status::Milestone
    }
}

/// One task update waiting for the server's `UpdateAck`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub(crate) struct Update {
    pub update_id: String,
    pub task_id: String,
    /// The idempotency key of the task the update belongs to.
    pub key: String,
    pub status: Status,
    pub detail: Option<Value>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub(crate) enum TaskState {
    Running,
    Finished,
    Cancelled,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub(crate) struct TaskRecord {
    pub key: String,
    pub task_id: String,
    pub capability: String,
    pub input: Value,
    pub state: TaskState,
    /// The final update of a finished task, kept so it can be sent again when the command is seen again.
    pub final_update: Option<Update>,
    /// The order tasks were accepted in; the oldest finished ones are dropped first.
    pub seq: u64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
struct Data {
    version: u32,
    paused: bool,
    control_keys: Vec<String>,
    next_seq: u64,
    tasks: BTreeMap<String, TaskRecord>,
    outbox: Vec<Update>,
}

/// What the store knows about an `ASSIGN` command's idempotency key.
#[derive(Debug, PartialEq)]
pub(crate) enum Assigned {
    /// A new key. The task is now on disk as running.
    New(TaskRecord),
    /// The task is running.
    Running,
    /// The task finished with this update. It is in the outbox again.
    Finished(Update),
    /// The task was cancelled.
    Cancelled,
}

/// What a `PAUSE` or `RESUME` command did to the stored pause state.
#[derive(Debug, PartialEq, Eq)]
pub(crate) enum Control {
    /// The key was seen before.
    Repeat,
    /// A new key that asks for the state the robot is already in.
    Unchanged,
    /// The pause state changed and is on disk.
    Changed,
}

pub(crate) struct Store {
    dir: PathBuf,
    robot_id: String,
    data: Data,
}

impl Store {
    /// Opens the state directory, creating it if needed, and reads `state.json` if there is one.
    pub fn open(dir: &Path, robot_id: &str) -> io::Result<Store> {
        fs::create_dir_all(dir)?;
        let path = dir.join(FILE);
        let data = match fs::read(&path) {
            Ok(bytes) => {
                let data: Data = serde_json::from_slice(&bytes).map_err(|e| {
                    io::Error::new(
                        io::ErrorKind::InvalidData,
                        format!("{} is not a kin-robot state file: {e}", path.display()),
                    )
                })?;
                if data.version != VERSION {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        format!(
                            "{} has version {}, this library reads version {VERSION}",
                            path.display(),
                            data.version
                        ),
                    ));
                }
                data
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => Data {
                version: VERSION,
                ..Data::default()
            },
            Err(e) => return Err(e),
        };
        Ok(Store {
            dir: dir.to_path_buf(),
            robot_id: robot_id.to_string(),
            data,
        })
    }

    /// Applies a change to a copy, writes the copy, and only then keeps it.
    fn change<T>(&mut self, f: impl FnOnce(&mut Data, &str) -> T) -> io::Result<T> {
        let mut next = self.data.clone();
        let out = f(&mut next, &self.robot_id);
        prune(&mut next);
        write(&self.dir, &next)?;
        self.data = next;
        Ok(out)
    }

    /// Looks up an `ASSIGN` by its idempotency key and records a new task as running.
    pub fn assign(&mut self, key: &str, task_id: &str, capability: &str, input: Value) -> io::Result<Assigned> {
        match self.data.tasks.get(key) {
            Some(t) if t.state == TaskState::Running => return Ok(Assigned::Running),
            Some(t) if t.state == TaskState::Cancelled => return Ok(Assigned::Cancelled),
            Some(t) => {
                let Some(update) = t.final_update.clone() else {
                    return Ok(Assigned::Cancelled);
                };
                if !self.data.outbox.iter().any(|u| u.update_id == update.update_id) {
                    let again = update.clone();
                    self.change(|d, _| d.outbox.push(again))?;
                }
                return Ok(Assigned::Finished(update));
            }
            None => {}
        }
        self.change(|d, _| {
            let record = TaskRecord {
                key: key.to_string(),
                task_id: task_id.to_string(),
                capability: capability.to_string(),
                input,
                state: TaskState::Running,
                final_update: None,
                seq: next_seq(d),
            };
            d.tasks.insert(key.to_string(), record.clone());
            Assigned::New(record)
        })
    }

    /// Records a milestone of a running task in the outbox. `None` if the task is not running any more.
    pub fn milestone(&mut self, key: &str, detail: Value) -> io::Result<Option<Update>> {
        self.update(key, Status::Milestone, Some(detail))
    }

    /// Records the final update of a running task: the task is finished and the update is in the outbox, in one
    /// write. `None` if the task is not running any more, as after a `CANCEL`.
    pub fn finish(&mut self, key: &str, status: Status, detail: Option<Value>) -> io::Result<Option<Update>> {
        debug_assert!(status.is_final());
        self.update(key, status, detail)
    }

    fn update(&mut self, key: &str, status: Status, detail: Option<Value>) -> io::Result<Option<Update>> {
        match self.data.tasks.get(key) {
            Some(t) if t.state == TaskState::Running => {}
            _ => return Ok(None),
        }
        self.change(|d, robot_id| {
            let seq = next_seq(d);
            let task = d.tasks.get_mut(key).expect("checked above");
            let update = Update {
                update_id: format!("{robot_id}-{seq}"),
                task_id: task.task_id.clone(),
                key: key.to_string(),
                status,
                detail,
            };
            if status.is_final() {
                task.state = TaskState::Finished;
                task.final_update = Some(update.clone());
            }
            d.outbox.push(update.clone());
            Some(update)
        })
    }

    /// Forgets a task after a `CANCEL`: its updates leave the outbox and its key is kept as cancelled, so the same
    /// `ASSIGN` seen again does not run it. With `only_key` just that task is cancelled; otherwise every task with
    /// this task id. Returns the keys of the tasks that were running.
    pub fn cancel(&mut self, task_id: &str, only_key: Option<&str>) -> io::Result<Vec<String>> {
        let hit = |t: &TaskRecord| t.task_id == task_id && only_key.map_or(true, |k| t.key == k);
        let touched = self.data.tasks.values().any(|t| hit(t) && t.state != TaskState::Cancelled)
            || self.data.outbox.iter().any(|u| u.task_id == task_id && only_key.map_or(true, |k| u.key == k));
        if !touched {
            return Ok(Vec::new());
        }
        self.change(|d, _| {
            let mut running = Vec::new();
            for t in d.tasks.values_mut().filter(|t| hit(t)) {
                if t.state == TaskState::Running {
                    running.push(t.key.clone());
                }
                t.state = TaskState::Cancelled;
                t.final_update = None;
            }
            d.outbox
                .retain(|u| !(u.task_id == task_id && only_key.map_or(true, |k| u.key == k)));
            running
        })
    }

    /// Removes an acknowledged update from the outbox and returns the same task's next update, which is due now.
    /// `None` if the update was not in the outbox or the task has nothing more to send.
    pub fn ack(&mut self, update_id: &str) -> io::Result<Option<Update>> {
        let Some(acked) = self.data.outbox.iter().find(|u| u.update_id == update_id) else {
            return Ok(None);
        };
        let key = acked.key.clone();
        self.change(|d, _| {
            d.outbox.retain(|u| u.update_id != update_id);
            d.outbox.iter().find(|u| u.key == key).cloned()
        })
    }

    /// The updates to send now: for each task, the oldest one in the outbox. A task's next update is sent only
    /// after the one before it is acknowledged, so the server records a task's updates in order and a milestone
    /// sent again is always the last one the server has.
    pub fn due(&self) -> Vec<Update> {
        let mut out: Vec<Update> = Vec::new();
        for u in &self.data.outbox {
            if !out.iter().any(|first| first.key == u.key) {
                out.push(u.clone());
            }
        }
        out
    }

    /// True if this update is the oldest one in the outbox for its task.
    pub fn is_due(&self, update: &Update) -> bool {
        self.data.outbox.iter().find(|u| u.key == update.key).is_some_and(|u| u.update_id == update.update_id)
    }

    /// Applies a `PAUSE` (`paused` true) or `RESUME` with this idempotency key.
    pub fn control(&mut self, key: &str, paused: bool) -> io::Result<Control> {
        if self.data.control_keys.iter().any(|k| k == key) {
            return Ok(Control::Repeat);
        }
        let changed = self.data.paused != paused;
        self.change(|d, _| {
            d.control_keys.push(key.to_string());
            if d.control_keys.len() > KEEP_CONTROL_KEYS {
                let extra = d.control_keys.len() - KEEP_CONTROL_KEYS;
                d.control_keys.drain(..extra);
            }
            d.paused = paused;
        })?;
        Ok(if changed { Control::Changed } else { Control::Unchanged })
    }

    pub fn paused(&self) -> bool {
        self.data.paused
    }

    /// Whether a task with this idempotency key and task id is on disk, in any state.
    pub fn has_task(&self, key: &str, task_id: &str) -> bool {
        self.data.tasks.get(key).is_some_and(|t| t.task_id == task_id)
    }

    /// The updates waiting for an acknowledgement, oldest first.
    #[cfg(test)]
    pub fn outbox(&self) -> Vec<Update> {
        self.data.outbox.clone()
    }

    /// The tasks recorded as running, in the order they were accepted.
    pub fn running(&self) -> Vec<TaskRecord> {
        let mut out: Vec<TaskRecord> = self
            .data
            .tasks
            .values()
            .filter(|t| t.state == TaskState::Running)
            .cloned()
            .collect();
        out.sort_by_key(|t| t.seq);
        out
    }

    /// What `Hello.held_task_ids` lists: every running task and every task with a final update in the outbox.
    pub fn held_task_ids(&self) -> Vec<String> {
        let mut out: Vec<String> = Vec::new();
        let running = self.data.tasks.values().filter(|t| t.state == TaskState::Running).map(|t| &t.task_id);
        let unacked = self.data.outbox.iter().filter(|u| u.status.is_final()).map(|u| &u.task_id);
        for id in running.chain(unacked) {
            if !out.contains(id) {
                out.push(id.clone());
            }
        }
        out
    }

    #[cfg(test)]
    fn task(&self, key: &str) -> Option<&TaskRecord> {
        self.data.tasks.get(key)
    }

    #[cfg(test)]
    fn task_count(&self) -> usize {
        self.data.tasks.len()
    }
}

fn next_seq(d: &mut Data) -> u64 {
    d.next_seq += 1;
    d.next_seq
}

/// Drops the oldest finished and cancelled tasks beyond [`KEEP_FINISHED`]. A task whose final update is still in the
/// outbox is kept.
fn prune(d: &mut Data) {
    let mut ended: Vec<(u64, String)> = d
        .tasks
        .values()
        .filter(|t| t.state != TaskState::Running)
        .map(|t| (t.seq, t.key.clone()))
        .collect();
    if ended.len() <= KEEP_FINISHED {
        return;
    }
    ended.sort();
    let mut extra = ended.len() - KEEP_FINISHED;
    for (_, key) in ended {
        if extra == 0 {
            break;
        }
        if d.outbox.iter().any(|u| u.key == key) {
            continue;
        }
        d.tasks.remove(&key);
        extra -= 1;
    }
}

fn write(dir: &Path, data: &Data) -> io::Result<()> {
    let bytes = serde_json::to_vec(data).map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
    let temp = dir.join(TEMP);
    {
        let mut f = File::create(&temp)?;
        f.write_all(&bytes)?;
        f.sync_all()?;
    }
    fs::rename(&temp, dir.join(FILE))?;
    // Make the rename itself last through a power cut, where the platform lets a directory be synced.
    if let Ok(d) = File::open(dir) {
        let _ = d.sync_all();
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use std::sync::atomic::{AtomicU32, Ordering};

    static N: AtomicU32 = AtomicU32::new(0);

    fn dir(name: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!(
            "kin-robot-store-{}-{}-{name}",
            std::process::id(),
            N.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = fs::remove_dir_all(&d);
        d
    }

    fn open(d: &Path) -> Store {
        Store::open(d, "r1").unwrap()
    }

    #[test]
    fn a_new_key_is_recorded_as_running_and_is_there_after_reopening() {
        let d = dir("assign");
        let mut s = open(&d);
        let a = s.assign("t1/a1", "t1", "move", json!({"to": "dock"})).unwrap();
        assert!(matches!(a, Assigned::New(ref r) if r.task_id == "t1" && r.input == json!({"to": "dock"})));
        assert_eq!(s.assign("t1/a1", "t1", "move", json!({})).unwrap(), Assigned::Running);

        let s = open(&d);
        let running = s.running();
        assert_eq!(running.len(), 1);
        assert_eq!(running[0].key, "t1/a1");
        assert_eq!(running[0].capability, "move");
        assert_eq!(s.held_task_ids(), vec!["t1".to_string()]);
        assert!(!d.join(TEMP).exists());
    }

    #[test]
    fn a_final_update_stays_in_the_outbox_until_acknowledged_across_a_reopen() {
        let d = dir("finish");
        let mut s = open(&d);
        s.assign("t1/a1", "t1", "move", json!({})).unwrap();
        let m = s.milestone("t1/a1", json!({"stage": "at-rack"})).unwrap().unwrap();
        let done = s.finish("t1/a1", Status::Done, Some(json!({"ok": true}))).unwrap().unwrap();
        assert_ne!(m.update_id, done.update_id);

        let mut s = open(&d);
        assert!(s.running().is_empty());
        assert_eq!(s.outbox(), vec![m.clone(), done.clone()]);
        assert_eq!(s.held_task_ids(), vec!["t1".to_string()]);

        // One update a task at a time: DONE is due only after the milestone is acknowledged.
        assert_eq!(s.due(), vec![m.clone()]);
        assert!(s.is_due(&m) && !s.is_due(&done));
        assert_eq!(s.ack(&m.update_id).unwrap(), Some(done.clone()));
        assert_eq!(s.ack(&m.update_id).unwrap(), None);
        assert_eq!(s.due(), vec![done.clone()]);
        assert_eq!(s.ack(&done.update_id).unwrap(), None);
        assert!(s.outbox().is_empty());
        let s = open(&d);
        assert!(s.outbox().is_empty());
        assert!(s.held_task_ids().is_empty());
        assert_eq!(s.task("t1/a1").unwrap().state, TaskState::Finished);
    }

    #[test]
    fn a_finished_key_seen_again_puts_its_final_update_back_in_the_outbox() {
        let d = dir("again");
        let mut s = open(&d);
        s.assign("t1/a1", "t1", "move", json!({})).unwrap();
        let done = s.finish("t1/a1", Status::Fault, Some(json!({"error": "stuck"}))).unwrap().unwrap();
        s.ack(&done.update_id).unwrap();
        assert!(s.outbox().is_empty());

        assert_eq!(s.assign("t1/a1", "t1", "move", json!({})).unwrap(), Assigned::Finished(done.clone()));
        assert_eq!(s.outbox(), vec![done.clone()]);
        // Seen once more while it is still unacknowledged: one copy only.
        s.assign("t1/a1", "t1", "move", json!({})).unwrap();
        assert_eq!(s.outbox().len(), 1);
    }

    #[test]
    fn a_task_finishes_once() {
        let d = dir("once");
        let mut s = open(&d);
        s.assign("t1/a1", "t1", "move", json!({})).unwrap();
        assert!(s.finish("t1/a1", Status::Done, None).unwrap().is_some());
        assert!(s.finish("t1/a1", Status::Fault, None).unwrap().is_none());
        assert!(s.milestone("t1/a1", json!(1)).unwrap().is_none());
        assert!(s.finish("unknown", Status::Done, None).unwrap().is_none());
        assert_eq!(s.outbox().len(), 1);
    }

    #[test]
    fn cancel_drops_the_updates_and_keeps_the_key_as_cancelled() {
        let d = dir("cancel");
        let mut s = open(&d);
        s.assign("t1/a1", "t1", "move", json!({})).unwrap();
        s.assign("t2/a1", "t2", "move", json!({})).unwrap();
        s.milestone("t1/a1", json!({"stage": 1})).unwrap();
        let other = s.milestone("t2/a1", json!({"stage": 1})).unwrap().unwrap();

        // The oldest update of each task is due.
        assert_eq!(s.due().len(), 2);
        assert_eq!(s.cancel("t1", None).unwrap(), vec!["t1/a1".to_string()]);
        assert_eq!(s.outbox(), vec![other]);
        assert!(s.finish("t1/a1", Status::Done, None).unwrap().is_none());
        assert!(s.cancel("t1", None).unwrap().is_empty());

        let mut s = open(&d);
        assert_eq!(s.assign("t1/a1", "t1", "move", json!({})).unwrap(), Assigned::Cancelled);
        assert_eq!(s.held_task_ids(), vec!["t2".to_string()]);
    }

    #[test]
    fn cancel_of_a_finished_task_drops_its_unacknowledged_final_update() {
        let d = dir("cancel-finished");
        let mut s = open(&d);
        s.assign("t1/a1", "t1", "move", json!({})).unwrap();
        s.finish("t1/a1", Status::Done, None).unwrap();
        assert!(s.cancel("t1", None).unwrap().is_empty());
        assert!(s.outbox().is_empty());
        assert!(open(&d).held_task_ids().is_empty());
    }

    #[test]
    fn cancel_with_a_key_leaves_another_attempt_of_the_same_task_alone() {
        let d = dir("cancel-key");
        let mut s = open(&d);
        s.assign("t1/a1", "t1", "move", json!({})).unwrap();
        s.finish("t1/a1", Status::Fault, None).unwrap();
        s.assign("t1/a2", "t1", "move", json!({})).unwrap();
        assert!(s.cancel("t1", Some("t1/a1")).unwrap().is_empty());
        assert_eq!(s.running().len(), 1);
        assert_eq!(s.running()[0].key, "t1/a2");
        assert!(s.outbox().is_empty());
    }

    #[test]
    fn the_pause_state_is_stored_and_a_key_acts_once() {
        let d = dir("pause");
        let mut s = open(&d);
        assert!(!s.paused());
        assert_eq!(s.control("r1/pause#1", true).unwrap(), Control::Changed);
        assert_eq!(s.control("r1/pause#1", true).unwrap(), Control::Repeat);
        assert!(open(&d).paused());

        let mut s = open(&d);
        assert_eq!(s.control("r1/pause#2", false).unwrap(), Control::Changed);
        // The old PAUSE arrives late: it does not pause the robot again.
        assert_eq!(s.control("r1/pause#1", true).unwrap(), Control::Repeat);
        assert_eq!(s.control("r1/pause#3", false).unwrap(), Control::Unchanged);
        assert!(!open(&d).paused());
    }

    #[test]
    fn the_last_200_finished_tasks_are_kept() {
        let d = dir("prune");
        let mut s = open(&d);
        for i in 0..(KEEP_FINISHED + 5) {
            let key = format!("t{i}/a1");
            s.assign(&key, &format!("t{i}"), "move", json!({})).unwrap();
            let u = s.finish(&key, Status::Done, None).unwrap().unwrap();
            // The first task's update is never acknowledged.
            if i > 0 {
                s.ack(&u.update_id).unwrap();
            }
        }
        s.assign("live/a1", "live", "move", json!({})).unwrap();
        assert_eq!(s.task_count(), KEEP_FINISHED + 1);
        assert!(s.task("t0/a1").is_some(), "kept: its update is in the outbox");
        assert!(s.task("t1/a1").is_none());
        assert!(s.task("t5/a1").is_none());
        assert!(s.task("t6/a1").is_some());
        assert!(s.task("live/a1").is_some());
    }

    #[test]
    fn update_ids_do_not_repeat_after_a_reopen() {
        let d = dir("ids");
        let mut s = open(&d);
        s.assign("t1/a1", "t1", "move", json!({})).unwrap();
        let a = s.milestone("t1/a1", json!(1)).unwrap().unwrap();
        s.ack(&a.update_id).unwrap();
        let mut s = open(&d);
        let b = s.milestone("t1/a1", json!(2)).unwrap().unwrap();
        assert_ne!(a.update_id, b.update_id);
    }

    #[test]
    fn a_file_that_is_not_a_state_file_is_an_error() {
        let d = dir("corrupt");
        fs::create_dir_all(&d).unwrap();
        fs::write(d.join(FILE), b"not json").unwrap();
        let err = Store::open(&d, "r1").err().expect("refused");
        assert_eq!(err.kind(), io::ErrorKind::InvalidData);
    }

    #[test]
    fn a_change_that_cannot_be_written_is_not_applied() {
        let d = dir("unwritable");
        let mut s = open(&d);
        s.assign("t1/a1", "t1", "move", json!({})).unwrap();
        // A directory in the temp file's place makes the write fail.
        fs::create_dir_all(d.join(TEMP)).unwrap();
        assert!(s.finish("t1/a1", Status::Done, None).is_err());
        assert_eq!(s.running().len(), 1);
        assert!(s.outbox().is_empty());
        fs::remove_dir_all(d.join(TEMP)).unwrap();
        assert!(s.finish("t1/a1", Status::Done, None).unwrap().is_some());
    }
}
