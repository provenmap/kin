//! The scenarios S1 to S9 of `clients/README.md`, run against `kin-robot-dev-server`.
//!
//! One server is started for the whole test binary and stops when the binary exits and its standard input closes.
//! Every test uses its own robot ids and capability, so the tests can run side by side.
//!
//! The tests are skipped, with the reason printed, when the server is not installed. Build it from the repository
//! root with `./gradlew :kin-robot-testkit:installDist`, or point `KIN_ROBOT_DEV_SERVER` at the start script.

use std::collections::HashMap;
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

use kin_robot::{Error, OnRestart, Refusal, Robot, RobotHandle, Task, TaskError};
use serde_json::{json, Value};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::Notify;
use tokio::task::JoinHandle;

/// The dev server's `--token`. A placeholder for tests, not a secret.
const TOKEN: &str = "TOKEN";
const HOMEBREW_JDK: &str = "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home";
const LONG: Duration = Duration::from_secs(30);

// ---- the dev server ----

struct DevServer {
    port: u16,
    stdin: Mutex<ChildStdin>,
    lines: Arc<Mutex<Vec<String>>>,
    /// One `robots` query at a time, so its lines are not mixed with another's.
    query: tokio::sync::Mutex<()>,
}

static SERVER: OnceLock<Option<DevServer>> = OnceLock::new();

fn server() -> Option<&'static DevServer> {
    SERVER.get_or_init(DevServer::start).as_ref()
}

impl DevServer {
    fn start() -> Option<DevServer> {
        let bin = std::env::var_os("KIN_ROBOT_DEV_SERVER").map(PathBuf::from).unwrap_or_else(|| {
            Path::new(env!("CARGO_MANIFEST_DIR"))
                .join("../../../kin/robot-testkit/build/install/kin-robot-dev-server/bin/kin-robot-dev-server")
        });
        if !bin.exists() {
            println!(
                "SKIPPED: {} is not there. Run ./gradlew :kin-robot-testkit:installDist in the repository root.",
                bin.display()
            );
            return None;
        }
        let log = std::fs::File::create(scratch().join("dev-server.log")).expect("log file");
        let mut command = Command::new(&bin);
        command
            .args(["--port", "0", "--token", TOKEN, "--heartbeat-ms", "300"])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(log);
        if std::env::var_os("JAVA_HOME").is_none() && Path::new(HOMEBREW_JDK).exists() {
            command.env("JAVA_HOME", HOMEBREW_JDK);
        }
        let mut child = command.spawn().expect("the dev server starts");
        let stdin = child.stdin.take().expect("stdin");
        let stdout = child.stdout.take().expect("stdout");
        let lines = Arc::new(Mutex::new(Vec::new()));
        let sink = lines.clone();
        std::thread::spawn(move || {
            for line in BufReader::new(stdout).lines().map_while(Result::ok) {
                sink.lock().unwrap().push(line);
            }
            let _ = child.wait();
        });
        let deadline = Instant::now() + Duration::from_secs(90);
        let port = loop {
            let ready = lines.lock().unwrap().iter().find_map(|l| l.strip_prefix("ready ").map(str::to_string));
            if let Some(port) = ready {
                break port.trim().parse::<u16>().expect("a port");
            }
            assert!(Instant::now() < deadline, "the dev server did not print 'ready <port>' within 90 s");
            std::thread::sleep(Duration::from_millis(50));
        };
        Some(DevServer {
            port,
            stdin: Mutex::new(stdin),
            lines,
            query: tokio::sync::Mutex::new(()),
        })
    }

    fn url(&self) -> String {
        format!("http://127.0.0.1:{}", self.port)
    }

    fn send(&self, command: &str) {
        let mut stdin = self.stdin.lock().unwrap();
        writeln!(stdin, "{command}").expect("the dev server reads commands");
        stdin.flush().unwrap();
    }

    fn line_count(&self) -> usize {
        self.lines.lock().unwrap().len()
    }

    fn find(&self, from: usize, prefix: &str) -> Option<String> {
        self.lines.lock().unwrap().iter().skip(from).find(|l| l.starts_with(prefix)).cloned()
    }

    async fn wait_line(&self, from: usize, prefix: &str, limit: Duration) -> String {
        let deadline = Instant::now() + limit;
        loop {
            if let Some(line) = self.find(from, prefix) {
                return line;
            }
            if Instant::now() > deadline {
                let lines = self.lines.lock().unwrap();
                let tail: Vec<&String> = lines.iter().rev().take(15).rev().collect();
                panic!("no line starting with '{prefix}' within {limit:?}; the server's last lines: {tail:#?}");
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    }

    /// Starts a workflow with one task node for `capability` and returns the instance id.
    async fn start_task(&self, capability: &str, input: Value) -> String {
        self.send(&format!("task {capability} {input}"));
        let line = self.wait_line(0, &format!("started dev-{capability}-"), LONG).await;
        line["started ".len()..].to_string()
    }

    fn finished_line(&self, instance: &str) -> Option<String> {
        self.find(0, &format!("finished {instance} "))
    }

    fn finished_count(&self, instance: &str) -> usize {
        let prefix = format!("finished {instance} ");
        self.lines.lock().unwrap().iter().filter(|l| l.starts_with(&prefix)).count()
    }

    /// Waits for `finished <instance> <STATUS> <result JSON>` and returns the status and the result.
    async fn finished(&self, instance: &str) -> (String, Value) {
        let prefix = format!("finished {instance} ");
        let line = self.wait_line(0, &prefix, LONG).await;
        let (status, result) = line[prefix.len()..].split_once(' ').expect("a status and a result");
        (status.to_string(), serde_json::from_str(result).expect("the result is JSON"))
    }

    /// The `robots` command: robot id to (online, paused, task).
    async fn robots(&self) -> HashMap<String, (bool, bool, String)> {
        let _one = self.query.lock().await;
        let from = self.line_count();
        self.send("robots");
        self.wait_line(from, "end", LONG).await;
        let lines = self.lines.lock().unwrap();
        let mut out = HashMap::new();
        for line in lines.iter().skip(from) {
            if line == "end" {
                break;
            }
            let Some(rest) = line.strip_prefix("robot ") else { continue };
            let parts: Vec<&str> = rest.split(' ').collect();
            if let [id, online, paused, task] = parts.as_slice() {
                out.insert(
                    id.to_string(),
                    (*online == "online=true", *paused == "paused=true", task["task=".len()..].to_string()),
                );
            }
        }
        out
    }

    async fn wait_robot(&self, id: &str, what: &str, test: impl Fn(&(bool, bool, String)) -> bool) {
        let deadline = Instant::now() + LONG;
        loop {
            let robots = self.robots().await;
            if robots.get(id).is_some_and(&test) {
                return;
            }
            assert!(Instant::now() < deadline, "robot {id} is not {what}: {:?}", robots.get(id));
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
    }
}

// ---- helpers ----

fn scratch() -> PathBuf {
    let dir = Path::new(env!("CARGO_TARGET_TMPDIR")).join(format!("e2e-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

/// A fresh state directory for one robot.
fn state_dir(name: &str) -> PathBuf {
    let dir = scratch().join(name);
    let _ = std::fs::remove_dir_all(&dir);
    dir
}

async fn eventually(what: &str, limit: Duration, test: impl Fn() -> bool) {
    let deadline = Instant::now() + limit;
    while !test() {
        assert!(Instant::now() < deadline, "not within {limit:?}: {what}");
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
}

/// `state.json` of a state directory, or null when it is not there yet.
fn state(dir: &Path) -> Value {
    std::fs::read(dir.join("state.json"))
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .unwrap_or(Value::Null)
}

fn outbox(dir: &Path) -> Vec<Value> {
    state(dir)["outbox"].as_array().cloned().unwrap_or_default()
}

fn task_states(dir: &Path) -> Vec<String> {
    state(dir)["tasks"]
        .as_object()
        .map(|tasks| tasks.values().map(|t| t["state"].as_str().unwrap_or("?").to_string()).collect())
        .unwrap_or_default()
}

fn read_lines(file: &Path) -> Vec<String> {
    std::fs::read_to_string(file).map(|s| s.lines().map(str::to_string).collect()).unwrap_or_default()
}

fn start(robot: Robot) -> (RobotHandle, JoinHandle<Result<(), Error>>) {
    let handle = robot.handle();
    (handle, tokio::spawn(robot.run()))
}

async fn connected(handle: &RobotHandle) {
    eventually("the robot is connected", LONG, || handle.is_connected()).await;
}

async fn stop(handle: RobotHandle, run: JoinHandle<Result<(), Error>>) {
    handle.stop();
    let ended = tokio::time::timeout(LONG, run).await.expect("run returns after stop").expect("run does not panic");
    assert!(ended.is_ok(), "run returned {ended:?}");
}

/// A TCP proxy between a robot and the server that the test can cut and restore.
struct Proxy {
    port: u16,
    up: Arc<AtomicBool>,
    deaf: Arc<AtomicBool>,
    accepted: Arc<AtomicUsize>,
    connections: Arc<Mutex<Vec<JoinHandle<()>>>>,
    acceptor: JoinHandle<()>,
}

impl Proxy {
    async fn start(target_port: u16) -> Proxy {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let up = Arc::new(AtomicBool::new(true));
        let accepted = Arc::new(AtomicUsize::new(0));
        let connections: Arc<Mutex<Vec<JoinHandle<()>>>> = Arc::default();
        let deaf = Arc::new(AtomicBool::new(false));
        let (up2, accepted2, connections2, deaf2) = (up.clone(), accepted.clone(), connections.clone(), deaf.clone());
        let acceptor = tokio::spawn(async move {
            loop {
                let Ok((mut from, _)) = listener.accept().await else { return };
                let mut live = connections2.lock().unwrap();
                if !up2.load(Ordering::SeqCst) {
                    // The link is cut: the connection is closed at once.
                    continue;
                }
                accepted2.fetch_add(1, Ordering::SeqCst);
                let deaf = deaf2.clone();
                live.push(tokio::spawn(async move {
                    let Ok(mut to) = TcpStream::connect(("127.0.0.1", target_port)).await else { return };
                    let (mut from_read, mut from_write) = from.split();
                    let (mut to_read, mut to_write) = to.split();
                    let up = tokio::io::copy(&mut from_read, &mut to_write);
                    let down = async {
                        let mut buffer = [0u8; 8192];
                        loop {
                            match to_read.read(&mut buffer).await {
                                Ok(0) | Err(_) => return,
                                // A deaf robot: what the server sends is read and thrown away.
                                Ok(_) if deaf.load(Ordering::SeqCst) => {}
                                Ok(n) => {
                                    if from_write.write_all(&buffer[..n]).await.is_err() {
                                        return;
                                    }
                                }
                            }
                        }
                    };
                    // Either direction ending closes both.
                    tokio::select! {
                        _ = up => {}
                        _ = down => {}
                    }
                }));
            }
        });
        Proxy { port, up, deaf, accepted, connections, acceptor }
    }

    fn url(&self) -> String {
        format!("http://127.0.0.1:{}", self.port)
    }

    /// Stops forwarding and closes every connection. New connections are closed as they arrive.
    fn cut(&self) {
        let mut live = self.connections.lock().unwrap();
        self.up.store(false, Ordering::SeqCst);
        for connection in live.drain(..) {
            connection.abort();
        }
    }

    fn restore(&self) {
        self.deaf.store(false, Ordering::SeqCst);
        self.up.store(true, Ordering::SeqCst);
    }

    /// Keeps forwarding what the robot sends and drops what the server sends, so acknowledgements are lost.
    fn drop_what_the_server_sends(&self) {
        self.deaf.store(true, Ordering::SeqCst);
    }

    /// How many connections were forwarded to the server.
    fn accepted(&self) -> usize {
        self.accepted.load(Ordering::SeqCst)
    }
}

impl Drop for Proxy {
    fn drop(&mut self) {
        self.acceptor.abort();
        self.cut();
    }
}

/// A robot in its own process (`examples/e2e_worker.rs`), killed with SIGKILL.
struct Worker(Child);

impl Worker {
    fn spawn(robot_id: &str, url: &str, capability: &str, state_dir: &Path, record: &Path) -> Worker {
        // `cargo test` builds the examples into target/<profile>/examples, above this test binary.
        let exe = std::env::current_exe().unwrap();
        let bin = exe
            .ancestors()
            .map(|dir| dir.join("examples").join("e2e_worker"))
            .find(|bin| bin.exists())
            .unwrap_or_else(|| panic!("examples/e2e_worker is not built in any directory above {}", exe.display()));
        let child = Command::new(bin)
            .args([robot_id, url, TOKEN, capability])
            .arg(state_dir)
            .arg(record)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .expect("the worker starts");
        Worker(child)
    }

    /// SIGKILL: the process gets no chance to write or send anything.
    fn kill(mut self) {
        self.0.kill().expect("kill");
        self.0.wait().expect("wait");
    }
}

impl Drop for Worker {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

fn builder(robot_id: &str, url: &str, dir: &Path) -> kin_robot::RobotBuilder {
    Robot::builder(robot_id, "amr", url).token(TOKEN).state_dir(dir)
}

// ---- the scenarios ----

/// S1: a task is assigned and the handler returns.
#[tokio::test(flavor = "multi_thread")]
async fn s1_a_task_is_assigned_and_the_handler_returns() {
    let Some(server) = server() else { return };
    let dir = state_dir("s1");
    let robot = builder("rs-s1", &server.url(), &dir)
        .task("cap-s1", |task: Task| async move {
            assert!(!task.restarted());
            assert_eq!(task.capability(), "cap-s1");
            Ok::<Value, TaskError>(json!({"temperature": 41, "rack": task.input()["rack"]}))
        })
        .build()
        .unwrap();
    let (handle, run) = start(robot);
    connected(&handle).await;

    let instance = server.start_task("cap-s1", json!({"rack": "R-7"})).await;
    let (status, result) = server.finished(&instance).await;
    assert_eq!(status, "COMPLETED");
    assert_eq!(result["data"], json!({"temperature": 41, "rack": "R-7"}));
    assert_eq!(result["by"], "robot:rs-s1");

    // The server acknowledged DONE, so it left the outbox; the task is kept as finished.
    eventually("the outbox is empty", LONG, || outbox(&dir).is_empty()).await;
    assert_eq!(task_states(&dir), vec!["finished"]);
    stop(handle, run).await;
}

/// S2: the handler reports progress and two milestones.
#[tokio::test(flavor = "multi_thread")]
async fn s2_progress_and_two_milestones_reach_the_result_in_order() {
    let Some(server) = server() else { return };
    let dir = state_dir("s2");
    let robot = builder("rs-s2", &server.url(), &dir)
        .task("cap-s2", |task: Task| async move {
            task.progress(json!({"percent": 40})).await;
            task.milestone(json!({"stage": "at-rack"})).await;
            task.progress(json!({"percent": 80})).await;
            task.milestone(json!({"stage": "scanned"})).await;
            Ok::<Value, TaskError>(json!({"ok": true}))
        })
        .build()
        .unwrap();
    let (handle, run) = start(robot);
    connected(&handle).await;

    let instance = server.start_task("cap-s2", json!({})).await;
    let (status, result) = server.finished(&instance).await;
    assert_eq!(status, "COMPLETED");
    assert_eq!(result["data"], json!({"ok": true}));
    let stages: Vec<Value> = result["milestones"]
        .as_array()
        .expect("milestones")
        .iter()
        .map(|m| m["detail"].clone())
        .collect();
    assert_eq!(stages, vec![json!({"stage": "at-rack"}), json!({"stage": "scanned"})]);
    eventually("the outbox is empty", LONG, || outbox(&dir).is_empty()).await;
    stop(handle, run).await;
}

/// S3: the robot process is killed while the handler runs, then started again.
#[tokio::test(flavor = "multi_thread")]
async fn s3_a_killed_robot_runs_the_task_again_with_the_restart_flag() {
    let Some(server) = server() else { return };
    let dir = state_dir("s3");
    let record = scratch().join("s3-runs.txt");
    let _ = std::fs::remove_file(&record);

    let worker = Worker::spawn("rs-s3", &server.url(), "cap-s3", &dir, &record);
    server.wait_robot("rs-s3", "online", |r| r.0).await;
    let instance = server.start_task("cap-s3", json!({"sleep_ms": 600_000})).await;
    eventually("the handler started", LONG, || read_lines(&record).len() == 1).await;
    assert!(read_lines(&record)[0].ends_with("restarted=false"));

    worker.kill();
    assert!(server.finished_line(&instance).is_none());
    let _worker = Worker::spawn("rs-s3", &server.url(), "cap-s3", &dir, &record);

    let (status, result) = server.finished(&instance).await;
    assert_eq!(status, "COMPLETED");
    assert_eq!(result["data"], json!({"restarted": true}));
    let runs = read_lines(&record);
    assert_eq!(runs.len(), 2, "{runs:?}");
    assert!(runs[1].ends_with("restarted=true"));
    assert_eq!(runs[0].split(' ').nth(1), runs[1].split(' ').nth(1), "the same task id on both runs");

    tokio::time::sleep(Duration::from_secs(1)).await;
    assert_eq!(server.finished_count(&instance), 1, "the workflow completes once");
    assert_eq!(read_lines(&record).len(), 2);
}

/// S4: the link is cut while the handler runs, the handler finishes, the link comes back.
#[tokio::test(flavor = "multi_thread")]
async fn s4_a_result_made_while_the_link_is_cut_arrives_after_the_reconnect() {
    let Some(server) = server() else { return };
    let proxy = Proxy::start(server.port).await;
    let dir = state_dir("s4");
    let runs = Arc::new(AtomicUsize::new(0));
    let go = Arc::new(Notify::new());
    let (runs2, go2) = (runs.clone(), go.clone());
    let robot = builder("rs-s4", &proxy.url(), &dir)
        .task("cap-s4", move |task: Task| {
            let (runs, go) = (runs2.clone(), go2.clone());
            async move {
                runs.fetch_add(1, Ordering::SeqCst);
                go.notified().await;
                // Made with the link down: PROGRESS is dropped, the milestone is kept.
                task.progress(json!({"percent": 90})).await;
                task.milestone(json!({"stage": "offline-work"})).await;
                Ok::<Value, TaskError>(json!({"made": "offline"}))
            }
        })
        .build()
        .unwrap();
    let (handle, run) = start(robot);
    connected(&handle).await;

    let instance = server.start_task("cap-s4", json!({})).await;
    eventually("the handler started", LONG, || runs.load(Ordering::SeqCst) == 1).await;

    proxy.cut();
    eventually("the robot sees the link is down", LONG, || !handle.is_connected()).await;
    go.notify_one();
    eventually("DONE is in the outbox", LONG, || outbox(&dir).iter().any(|u| u["status"] == "done")).await;
    assert_eq!(outbox(&dir).len(), 2, "the milestone and DONE: {:?}", outbox(&dir));
    server.wait_robot("rs-s4", "offline", |r| !r.0).await;
    assert!(server.finished_line(&instance).is_none(), "nothing reached the server while the link was cut");

    proxy.restore();
    let (status, result) = server.finished(&instance).await;
    assert_eq!(status, "COMPLETED");
    assert_eq!(result["data"], json!({"made": "offline"}));
    assert_eq!(result["milestones"][0]["detail"], json!({"stage": "offline-work"}));
    assert!(handle.is_connected());
    eventually("the outbox is empty", LONG, || outbox(&dir).is_empty()).await;
    assert_eq!(runs.load(Ordering::SeqCst), 1, "the handler ran once");
    assert!(proxy.accepted() >= 2, "the robot connected again");
    stop(handle, run).await;
}

/// S5: the link is cut, the handler finishes, the process is killed, the link comes back, the process starts again.
#[tokio::test(flavor = "multi_thread")]
async fn s5_a_result_on_disk_survives_a_kill_and_the_handler_is_not_run_again() {
    let Some(server) = server() else { return };
    let proxy = Proxy::start(server.port).await;
    let dir = state_dir("s5");
    let record = scratch().join("s5-runs.txt");
    let _ = std::fs::remove_file(&record);

    let worker = Worker::spawn("rs-s5", &proxy.url(), "cap-s5", &dir, &record);
    server.wait_robot("rs-s5", "online", |r| r.0).await;
    let instance = server.start_task("cap-s5", json!({"sleep_ms": 1500})).await;
    eventually("the handler started", LONG, || read_lines(&record).len() == 1).await;

    proxy.cut();
    eventually("DONE is in the outbox on disk", LONG, || outbox(&dir).iter().any(|u| u["status"] == "done")).await;
    worker.kill();
    assert!(server.finished_line(&instance).is_none(), "nothing reached the server while the link was cut");

    proxy.restore();
    let _worker = Worker::spawn("rs-s5", &proxy.url(), "cap-s5", &dir, &record);
    let (status, result) = server.finished(&instance).await;
    assert_eq!(status, "COMPLETED");
    assert_eq!(result["data"], json!({"restarted": false}), "the result of the first and only run");

    eventually("the outbox is empty", LONG, || outbox(&dir).is_empty()).await;
    tokio::time::sleep(Duration::from_secs(1)).await;
    assert_eq!(read_lines(&record).len(), 1, "the handler is not run again");
    assert_eq!(server.finished_count(&instance), 1);
}

/// S6: the server pauses and resumes the robot.
#[tokio::test(flavor = "multi_thread")]
async fn s6_pause_and_resume_run_the_callbacks_and_are_stored() {
    let Some(server) = server() else { return };
    let dir = state_dir("s6");
    let pauses = Arc::new(AtomicUsize::new(0));
    let resumes = Arc::new(AtomicUsize::new(0));
    let (pauses2, resumes2) = (pauses.clone(), resumes.clone());
    let robot = builder("rs-s6", &server.url(), &dir)
        .capability("cap-s6")
        .on_pause(move || {
            let pauses = pauses2.clone();
            async move {
                pauses.fetch_add(1, Ordering::SeqCst);
            }
        })
        .on_resume(move || {
            let resumes = resumes2.clone();
            async move {
                resumes.fetch_add(1, Ordering::SeqCst);
            }
        })
        .build()
        .unwrap();
    let (handle, run) = start(robot);
    connected(&handle).await;
    server.wait_robot("rs-s6", "online", |r| r.0).await;

    server.send("pause rs-s6");
    eventually("the pause callback ran", LONG, || pauses.load(Ordering::SeqCst) == 1).await;
    assert!(handle.is_paused());
    assert_eq!(state(&dir)["paused"], true, "the pause state is on disk");
    server.wait_robot("rs-s6", "paused", |r| r.1).await;
    assert_eq!(resumes.load(Ordering::SeqCst), 0);

    server.send("resume rs-s6");
    eventually("the resume callback ran", LONG, || resumes.load(Ordering::SeqCst) == 1).await;
    assert!(!handle.is_paused());
    assert_eq!(state(&dir)["paused"], false);
    server.wait_robot("rs-s6", "resumed", |r| !r.1).await;

    // The server sends an unacknowledged command again after 2 s. Nothing more arrives: each was acknowledged.
    tokio::time::sleep(Duration::from_millis(2600)).await;
    assert_eq!((pauses.load(Ordering::SeqCst), resumes.load(Ordering::SeqCst)), (1, 1));
    // Heartbeats kept the robot online: the server takes it offline after 0.9 s of silence.
    assert!(server.robots().await["rs-s6"].0);
    stop(handle, run).await;
}

/// S7: the token is wrong.
#[tokio::test(flavor = "multi_thread")]
async fn s7_a_wrong_token_stops_the_client_for_good() {
    let Some(server) = server() else { return };
    let proxy = Proxy::start(server.port).await;
    let robot = Robot::builder("rs-s7", "amr", proxy.url())
        .token("WRONG-TOKEN")
        .state_dir(state_dir("s7"))
        .capability("cap-s7")
        .build()
        .unwrap();
    let handle = robot.handle();

    let ended = tokio::time::timeout(LONG, robot.run()).await.expect("run returns");
    match ended {
        Err(Error::Refused { reason, .. }) => assert_eq!(reason, Refusal::Unauthenticated),
        other => panic!("expected an authentication error, got {other:?}"),
    }
    assert!(!handle.is_connected());

    // Long enough for the first two reconnect waits (0.5 s, then 1 s), had there been any.
    tokio::time::sleep(Duration::from_secs(2)).await;
    assert_eq!(proxy.accepted(), 1, "the client does not connect again");
    assert!(!server.robots().await.contains_key("rs-s7"), "the robot was never enrolled");
}

/// S8: the handler raises an ordinary error on robot A while robot B is free.
#[tokio::test(flavor = "multi_thread")]
async fn s8_an_ordinary_error_is_a_fault_and_the_task_completes_on_another_robot() {
    let Some(server) = server() else { return };
    let (dir_a, dir_b) = (state_dir("s8-a"), state_dir("s8-b"));
    let runs_a = Arc::new(AtomicUsize::new(0));
    let runs_b = Arc::new(AtomicUsize::new(0));
    let fail = Arc::new(Notify::new());

    let (runs, fail2) = (runs_a.clone(), fail.clone());
    let a = builder("rs-s8-a", &server.url(), &dir_a)
        .task("cap-s8", move |_task: Task| {
            let (runs, fail) = (runs.clone(), fail2.clone());
            async move {
                runs.fetch_add(1, Ordering::SeqCst);
                fail.notified().await;
                Err::<Value, std::io::Error>(std::io::Error::other("gripper jammed"))
            }
        })
        .build()
        .unwrap();
    let (handle_a, run_a) = start(a);
    connected(&handle_a).await;

    // Only A is connected, so the task goes to A. A holds it until B is connected and free.
    let instance = server.start_task("cap-s8", json!({})).await;
    eventually("A's handler started", LONG, || runs_a.load(Ordering::SeqCst) == 1).await;

    let runs = runs_b.clone();
    let b = builder("rs-s8-b", &server.url(), &dir_b)
        .task("cap-s8", move |_task: Task| {
            let runs = runs.clone();
            async move {
                runs.fetch_add(1, Ordering::SeqCst);
                Ok::<Value, TaskError>(json!({"done_by": "b"}))
            }
        })
        .build()
        .unwrap();
    let (handle_b, run_b) = start(b);
    connected(&handle_b).await;
    server.wait_robot("rs-s8-b", "online and free", |r| r.0 && r.2 == "-").await;
    assert_eq!(runs_b.load(Ordering::SeqCst), 0);

    fail.notify_one();
    let (status, result) = server.finished(&instance).await;
    assert_eq!(status, "COMPLETED");
    assert_eq!(result["by"], "robot:rs-s8-b");
    assert_eq!(result["data"], json!({"done_by": "b"}));
    assert_eq!((runs_a.load(Ordering::SeqCst), runs_b.load(Ordering::SeqCst)), (1, 1));

    // A's task is on disk as finished, and its FAULT was acknowledged.
    eventually("A's outbox is empty", LONG, || outbox(&dir_a).is_empty()).await;
    assert_eq!(task_states(&dir_a), vec!["finished"]);
    let fault = state(&dir_a)["tasks"].as_object().unwrap().values().next().unwrap()["final_update"].clone();
    assert_eq!(fault["status"], "fault");
    assert_eq!(fault["detail"], json!({"error": "gripper jammed"}));
    stop(handle_a, run_a).await;
    stop(handle_b, run_b).await;
}

/// Sets its flag when the handler's future is dropped.
struct DropFlag(Arc<AtomicBool>);

impl Drop for DropFlag {
    fn drop(&mut self) {
        self.0.store(true, Ordering::SeqCst);
    }
}

/// S9: the robot is retired while its handler runs.
#[tokio::test(flavor = "multi_thread")]
async fn s9_retiring_the_robot_cancels_the_handler_and_no_update_is_sent() {
    let Some(server) = server() else { return };
    let dir = state_dir("s9");
    let started = Arc::new(AtomicBool::new(false));
    let dropped = Arc::new(AtomicBool::new(false));
    let saw_cancel = Arc::new(AtomicBool::new(false));
    let (started2, dropped2, saw_cancel2) = (started.clone(), dropped.clone(), saw_cancel.clone());
    let robot = builder("rs-s9", &server.url(), &dir)
        .task("cap-s9", move |task: Task| {
            let (started, dropped, saw_cancel) = (started2.clone(), dropped2.clone(), saw_cancel2.clone());
            async move {
                // Work started elsewhere learns of the cancel through `cancelled()`.
                let watcher = task.clone();
                tokio::spawn(async move {
                    watcher.cancelled().await;
                    saw_cancel.store(true, Ordering::SeqCst);
                });
                let _flag = DropFlag(dropped);
                started.store(true, Ordering::SeqCst);
                std::future::pending::<()>().await;
                Ok::<Value, TaskError>(json!({"never": "sent"}))
            }
        })
        .build()
        .unwrap();
    let (handle, run) = start(robot);
    connected(&handle).await;

    let instance = server.start_task("cap-s9", json!({})).await;
    eventually("the handler started", LONG, || started.load(Ordering::SeqCst)).await;
    assert_eq!(task_states(&dir), vec!["running"]);

    server.send("retire rs-s9");
    server.wait_line(0, "retired rs-s9", LONG).await;
    eventually("the handler's future is dropped", LONG, || dropped.load(Ordering::SeqCst)).await;
    eventually("cancelled() resolved", LONG, || saw_cancel.load(Ordering::SeqCst)).await;

    // No update: the outbox is empty, and stays empty past a resend interval, and the task is forgotten.
    assert_eq!(task_states(&dir), vec!["cancelled"]);
    tokio::time::sleep(Duration::from_millis(3500)).await;
    assert!(outbox(&dir).is_empty(), "{:?}", outbox(&dir));
    assert_eq!(task_states(&dir), vec!["cancelled"]);
    assert!(server.finished_line(&instance).is_none(), "no result came from the retired robot");

    // The server keeps the stream of a robot it retires. The next connection is refused for good.
    assert!(handle.is_connected());
    stop(handle, run).await;
    let again = builder("rs-s9", &server.url(), &dir).capability("cap-s9").build().unwrap();
    match tokio::time::timeout(LONG, again.run()).await.expect("run returns") {
        Err(Error::Refused { reason, .. }) => assert_eq!(reason, Refusal::Retired),
        other => panic!("expected the retired robot to be refused, got {other:?}"),
    }
}

// ---- beyond the nine scenarios ----

/// Rule 8: a handler reads the pause state and waits for the resume.
#[tokio::test(flavor = "multi_thread")]
async fn a_handler_waits_while_the_robot_is_paused() {
    let Some(server) = server() else { return };
    let dir = state_dir("pause-wait");
    let started = Arc::new(AtomicBool::new(false));
    let started2 = started.clone();
    let robot = builder("rs-pw", &server.url(), &dir)
        .task("cap-pw", move |task: Task| {
            let started = started2.clone();
            async move {
                started.store(true, Ordering::SeqCst);
                while !task.is_paused() {
                    tokio::time::sleep(Duration::from_millis(20)).await;
                }
                task.wait_if_paused().await;
                Ok::<Value, TaskError>(json!({"paused_now": task.is_paused()}))
            }
        })
        .build()
        .unwrap();
    let (handle, run) = start(robot);
    connected(&handle).await;

    let instance = server.start_task("cap-pw", json!({})).await;
    eventually("the handler started", LONG, || started.load(Ordering::SeqCst)).await;
    server.send("pause rs-pw");
    eventually("the robot is paused", LONG, || handle.is_paused()).await;
    tokio::time::sleep(Duration::from_millis(700)).await;
    assert!(server.finished_line(&instance).is_none(), "the handler holds while paused");

    server.send("resume rs-pw");
    let (status, result) = server.finished(&instance).await;
    assert_eq!(status, "COMPLETED");
    assert_eq!(result["data"], json!({"paused_now": false}));
    stop(handle, run).await;
}

/// Rule 9 with `OnRestart::Fault`, and rule 4's "no handler": the task goes to another robot.
#[tokio::test(flavor = "multi_thread")]
async fn on_restart_fault_gives_the_task_to_another_robot() {
    let Some(server) = server() else { return };
    let (dir_a, dir_b) = (state_dir("rf-a"), state_dir("rf-b"));
    let runs_a = Arc::new(AtomicUsize::new(0));
    let handler = |runs: Arc<AtomicUsize>| {
        move |_task: Task| {
            let runs = runs.clone();
            async move {
                runs.fetch_add(1, Ordering::SeqCst);
                std::future::pending::<()>().await;
                Ok::<Value, TaskError>(json!({}))
            }
        }
    };

    let a = builder("rs-rf-a", &server.url(), &dir_a).task("cap-rf", handler(runs_a.clone())).build().unwrap();
    let (handle_a, run_a) = start(a);
    connected(&handle_a).await;
    let instance = server.start_task("cap-rf", json!({})).await;
    eventually("A's handler started", LONG, || runs_a.load(Ordering::SeqCst) == 1).await;

    // A stops with the task running. It stays on disk as running.
    stop(handle_a, run_a).await;
    assert_eq!(task_states(&dir_a), vec!["running"]);

    let b = builder("rs-rf-b", &server.url(), &dir_b)
        .task("cap-rf", |_task: Task| async move { Ok::<Value, TaskError>(json!({"done_by": "b"})) })
        .build()
        .unwrap();
    let (handle_b, run_b) = start(b);
    connected(&handle_b).await;
    assert!(server.finished_line(&instance).is_none());

    // A starts again and sends FAULT for the task without running its handler.
    let a = builder("rs-rf-a", &server.url(), &dir_a)
        .on_restart(OnRestart::Fault)
        .task("cap-rf", handler(runs_a.clone()))
        .build()
        .unwrap();
    let (handle_a, run_a) = start(a);
    let (status, result) = server.finished(&instance).await;
    assert_eq!(status, "COMPLETED");
    assert_eq!(result["by"], "robot:rs-rf-b");
    assert_eq!(runs_a.load(Ordering::SeqCst), 1, "A's handler is not run again");
    stop(handle_a, run_a).await;
    stop(handle_b, run_b).await;
}

/// Rule 4: with no handler for the capability the robot sends `FAULT`.
#[tokio::test(flavor = "multi_thread")]
async fn a_task_with_no_handler_is_a_fault() {
    let Some(server) = server() else { return };
    let (dir_a, dir_b) = (state_dir("nh-a"), state_dir("nh-b"));
    let a = builder("rs-nh-a", &server.url(), &dir_a).capability("cap-nh").build().unwrap();
    let (handle_a, run_a) = start(a);
    connected(&handle_a).await;
    let instance = server.start_task("cap-nh", json!({})).await;
    eventually("A answered with a final update", LONG, || task_states(&dir_a) == vec!["finished"]).await;

    let b = builder("rs-nh-b", &server.url(), &dir_b)
        .task("cap-nh", |_task: Task| async move { Ok::<Value, TaskError>(json!({"done_by": "b"})) })
        .build()
        .unwrap();
    let (handle_b, run_b) = start(b);
    let (status, result) = server.finished(&instance).await;
    assert_eq!(status, "COMPLETED");
    assert_eq!(result["by"], "robot:rs-nh-b");
    stop(handle_a, run_a).await;
    stop(handle_b, run_b).await;
}

/// Rule 5: a milestone whose acknowledgement was lost is sent again and recorded once.
#[tokio::test(flavor = "multi_thread")]
async fn milestones_with_lost_acknowledgements_are_recorded_once() {
    let Some(server) = server() else { return };
    let proxy = Proxy::start(server.port).await;
    let dir = state_dir("lost-ack");
    let step = Arc::new(Notify::new());
    let started = Arc::new(AtomicBool::new(false));
    let (step2, started2) = (step.clone(), started.clone());
    let robot = builder("rs-la", &proxy.url(), &dir)
        .task("cap-la", move |task: Task| {
            let (step, started) = (step2.clone(), started2.clone());
            async move {
                started.store(true, Ordering::SeqCst);
                step.notified().await;
                task.milestone(json!({"stage": "one"})).await;
                task.milestone(json!({"stage": "two"})).await;
                step.notified().await;
                Ok::<Value, TaskError>(json!({"ok": true}))
            }
        })
        .build()
        .unwrap();
    let (handle, run) = start(robot);
    connected(&handle).await;
    let instance = server.start_task("cap-la", json!({})).await;
    eventually("the handler started", LONG, || started.load(Ordering::SeqCst)).await;

    // The server gets the milestones; its acknowledgements do not reach the robot.
    proxy.drop_what_the_server_sends();
    step.notify_one();
    eventually("both milestones are in the outbox", LONG, || outbox(&dir).len() == 2).await;
    tokio::time::sleep(Duration::from_millis(500)).await;
    proxy.cut();
    eventually("the robot sees the link is down", LONG, || !handle.is_connected()).await;
    proxy.restore();
    connected(&handle).await;
    eventually("the milestones are acknowledged", LONG, || outbox(&dir).is_empty()).await;

    step.notify_one();
    let (status, result) = server.finished(&instance).await;
    assert_eq!(status, "COMPLETED");
    let stages: Vec<Value> = result["milestones"].as_array().expect("milestones").iter().map(|m| m["detail"].clone()).collect();
    assert_eq!(stages, vec![json!({"stage": "one"}), json!({"stage": "two"})]);
    stop(handle, run).await;
}

/// Rule 2: a fleet the server does not have ends the client for good.
#[tokio::test(flavor = "multi_thread")]
async fn an_unknown_fleet_stops_the_client_for_good() {
    let Some(server) = server() else { return };
    let robot = Robot::builder("rs-nf", "no-such-fleet", server.url())
        .token(TOKEN)
        .state_dir(state_dir("nf"))
        .build()
        .unwrap();
    match tokio::time::timeout(LONG, robot.run()).await.expect("run returns") {
        Err(Error::Refused { reason, .. }) => assert_eq!(reason, Refusal::NoSuchFleet),
        other => panic!("expected NOT_FOUND to end the client, got {other:?}"),
    }
}
