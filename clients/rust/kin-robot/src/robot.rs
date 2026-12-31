use std::collections::hash_map::RandomState;
use std::collections::HashMap;
use std::future::Future;
use std::hash::{BuildHasher, Hasher};
use std::path::PathBuf;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use serde_json::{json, Value};
use tokio::sync::{mpsc, watch};
use tokio::task::AbortHandle;
use tokio::time::{interval_at, sleep, timeout, Instant, MissedTickBehavior};
use tokio_stream::wrappers::ReceiverStream;
use tokio_stream::StreamExt;
use tonic::metadata::{Ascii, MetadataValue};
use tonic::transport::{Certificate, ClientTlsConfig, Endpoint};
use tonic::{Code, Request};

use crate::error::{Error, Refusal};
use crate::proto::robot_link_client::RobotLinkClient;
use crate::proto::{self, command::Kind, robot_message::Body, server_message};
use crate::store::{Assigned, Control, Status, Store, TaskRecord, Update};
use crate::task::{Task, TaskError};

type BoxFuture<T> = Pin<Box<dyn Future<Output = T> + Send + 'static>>;
type Handler = Arc<dyn Fn(Task) -> BoxFuture<Result<Value, TaskError>> + Send + Sync>;
type Callback = Arc<dyn Fn() -> BoxFuture<()> + Send + Sync>;

const CLIENT: &str = concat!("kin-robot-rust/", env!("CARGO_PKG_VERSION"));
const FIRST_WAIT: Duration = Duration::from_millis(500);
const LONGEST_WAIT: Duration = Duration::from_secs(30);
/// Messages waiting to be written to the stream. When it is full the link counts as lost.
const SEND_QUEUE: usize = 256;

/// What to do with a task that was running when the process stopped.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum OnRestart {
    /// Run the handler again. [`Task::restarted`] is true on that run.
    #[default]
    Rerun,
    /// Send `FAULT` for the task without running the handler, so the workflow's retry can give it to another robot.
    Fault,
}

/// Builds a [`Robot`]. Made with [`Robot::builder`].
pub struct RobotBuilder {
    robot_id: String,
    fleet: String,
    endpoint: String,
    token: Option<String>,
    capabilities: Vec<String>,
    location: String,
    state_dir: Option<PathBuf>,
    on_restart: OnRestart,
    handlers: HashMap<String, Handler>,
    on_pause: Option<Callback>,
    on_resume: Option<Callback>,
    resend_interval: Duration,
    connect_timeout: Duration,
    ca_certificate: Option<Vec<u8>>,
    tls_domain: Option<String>,
    http2_keep_alive: Option<Duration>,
}

impl RobotBuilder {
    /// The robot's token, sent as `authorization: Bearer <token>`. Leave it out only for a server that takes any
    /// robot, such as `kin-robot-dev-server` started without `--token`.
    pub fn token(mut self, token: impl Into<String>) -> Self {
        self.token = Some(token.into());
        self
    }

    /// Adds a capability to `Hello.capabilities`. [`RobotBuilder::task`] adds its capability too, so call this only
    /// for a capability with no handler; a task for one of those is answered with `FAULT`.
    pub fn capability(mut self, name: impl Into<String>) -> Self {
        let name = name.into();
        if !self.capabilities.contains(&name) {
            self.capabilities.push(name);
        }
        self
    }

    /// A site, hall or zone the server's assignment rules can read.
    pub fn location(mut self, location: impl Into<String>) -> Self {
        self.location = location.into();
        self
    }

    /// The directory for `state.json`. Required. One directory belongs to one robot process.
    pub fn state_dir(mut self, dir: impl Into<PathBuf>) -> Self {
        self.state_dir = Some(dir.into());
        self
    }

    /// What to do with a task that was running when the process stopped. [`OnRestart::Rerun`] unless set.
    pub fn on_restart(mut self, choice: OnRestart) -> Self {
        self.on_restart = choice;
        self
    }

    /// Registers the handler for a capability and adds the capability to `Hello.capabilities`.
    ///
    /// `Ok(value)` is sent as `DONE` with the value as the step's result. `Err` is sent as `FAILED` for
    /// [`TaskError::failed`] and as `FAULT` for every other error; a handler that panics is a `FAULT` too.
    pub fn task<F, Fut, E>(mut self, capability: impl Into<String>, handler: F) -> Self
    where
        F: Fn(Task) -> Fut + Send + Sync + 'static,
        Fut: Future<Output = Result<Value, E>> + Send + 'static,
        E: Into<TaskError>,
    {
        let capability = capability.into();
        let handler: Handler = Arc::new(move |task| {
            let fut = handler(task);
            Box::pin(async move { fut.await.map_err(Into::into) })
        });
        self.handlers.insert(capability.clone(), handler);
        self.capability(capability)
    }

    /// Runs after a `PAUSE` from the server changed the stored pause state.
    pub fn on_pause<F, Fut>(mut self, callback: F) -> Self
    where
        F: Fn() -> Fut + Send + Sync + 'static,
        Fut: Future<Output = ()> + Send + 'static,
    {
        self.on_pause = Some(Arc::new(move || Box::pin(callback())));
        self
    }

    /// Runs after a `RESUME` from the server changed the stored pause state.
    pub fn on_resume<F, Fut>(mut self, callback: F) -> Self
    where
        F: Fn() -> Fut + Send + Sync + 'static,
        Fut: Future<Output = ()> + Send + 'static,
    {
        self.on_resume = Some(Arc::new(move || Box::pin(callback())));
        self
    }

    /// How often unacknowledged updates are sent again while the link is up. 3 s unless set.
    pub fn resend_interval(mut self, every: Duration) -> Self {
        self.resend_interval = every;
        self
    }

    /// The longest wait for the TCP connection, and then for the server's `Welcome`. 10 s unless set.
    pub fn connect_timeout(mut self, limit: Duration) -> Self {
        self.connect_timeout = limit;
        self
    }

    /// A PEM certificate to trust in place of the built-in web roots, for a server with a private CA.
    /// Only for an `https://` endpoint.
    pub fn ca_certificate(mut self, pem: impl Into<Vec<u8>>) -> Self {
        self.ca_certificate = Some(pem.into());
        self
    }

    /// The name to check the server's certificate against, when it differs from the endpoint's host.
    /// Only for an `https://` endpoint.
    pub fn tls_domain(mut self, name: impl Into<String>) -> Self {
        self.tls_domain = Some(name.into());
        self
    }

    /// Sends an HTTP/2 ping this often and drops the connection when no answer comes within 20 s. Off unless set.
    /// A gRPC server refuses pings that come more often than it permits (grpc-java: 5 minutes by default) by
    /// closing the connection, so set this no lower than the server's limit.
    pub fn http2_keep_alive(mut self, every: Duration) -> Self {
        self.http2_keep_alive = Some(every);
        self
    }

    /// Checks the options and opens the state directory. Nothing connects until [`Robot::run`].
    pub fn build(self) -> Result<Robot, Error> {
        if self.robot_id.trim().is_empty() {
            return Err(Error::Config("the robot id is empty".into()));
        }
        if self.fleet.trim().is_empty() {
            return Err(Error::Config("the fleet name is empty".into()));
        }
        let tls = if self.endpoint.starts_with("https://") {
            true
        } else if self.endpoint.starts_with("http://") {
            false
        } else {
            return Err(Error::Config(format!(
                "the endpoint '{}' must start with https:// or, for plain text, http://",
                self.endpoint
            )));
        };
        if !tls && (self.ca_certificate.is_some() || self.tls_domain.is_some()) {
            return Err(Error::Config(
                "ca_certificate and tls_domain need an https:// endpoint".into(),
            ));
        }
        let auth = match &self.token {
            Some(token) => Some(
                format!("Bearer {token}")
                    .parse::<MetadataValue<Ascii>>()
                    .map_err(|_| Error::Config("the token has characters a gRPC header cannot carry".into()))?,
            ),
            None => None,
        };
        let state_dir = self
            .state_dir
            .ok_or_else(|| Error::Config("state_dir is not set".into()))?;

        let bad_endpoint = |e: tonic::transport::Error| Error::Config(format!("the endpoint cannot be used: {e}"));
        let mut endpoint = Endpoint::from_shared(self.endpoint.clone())
            .map_err(bad_endpoint)?
            .connect_timeout(self.connect_timeout)
            .tcp_nodelay(true)
            .tcp_keepalive(Some(Duration::from_secs(20)))
            .tcp_keepalive_interval(Some(Duration::from_secs(5)))
            .tcp_keepalive_retries(Some(3));
        if let Some(every) = self.http2_keep_alive {
            endpoint = endpoint
                .http2_keep_alive_interval(every)
                .keep_alive_timeout(Duration::from_secs(20))
                .keep_alive_while_idle(true);
        }
        if tls {
            let mut config = match &self.ca_certificate {
                Some(pem) => ClientTlsConfig::new().ca_certificate(Certificate::from_pem(pem)),
                None => ClientTlsConfig::new().with_webpki_roots(),
            };
            if let Some(name) = &self.tls_domain {
                config = config.domain_name(name.clone());
            }
            endpoint = endpoint.tls_config(config).map_err(bad_endpoint)?;
        }

        let store = Store::open(&state_dir, &self.robot_id).map_err(Error::Store)?;
        let (paused, _) = watch::channel(store.paused());
        let (stop, _) = watch::channel(false);
        let (callbacks, callbacks_rx) = mpsc::unbounded_channel();
        let shared = Arc::new(Shared {
            robot_id: self.robot_id,
            fleet: self.fleet,
            capabilities: self.capabilities,
            location: self.location,
            auth,
            on_restart: self.on_restart,
            resend_interval: self.resend_interval.max(Duration::from_millis(50)),
            connect_timeout: self.connect_timeout,
            handlers: self.handlers,
            on_pause: self.on_pause,
            on_resume: self.on_resume,
            store: Mutex::new(store),
            link: Mutex::new(None),
            running: Mutex::new(HashMap::new()),
            report: Mutex::new(None),
            paused,
            stop,
            connected: AtomicBool::new(false),
            callbacks,
            progress_seq: AtomicU64::new(0),
            boot: random(),
        });
        Ok(Robot {
            shared,
            endpoint,
            callbacks_rx,
        })
    }
}

/// A robot's connection to a Kin runtime's `RobotGateway`.
///
/// ```no_run
/// use kin_robot::{Robot, Task, TaskError};
/// use serde_json::{json, Value};
///
/// #[tokio::main]
/// async fn main() -> Result<(), kin_robot::Error> {
///     let robot = Robot::builder("amr-12", "amr", "https://kin.example.com:7443")
///         .token(std::env::var("KIN_ROBOT_TOKEN").unwrap_or_default())
///         .state_dir("/var/lib/kin-robot")
///         .task("inspect-rack", |task: Task| async move {
///             task.milestone(json!({"stage": "at-rack"})).await;
///             Ok::<Value, TaskError>(json!({"temperature": 41}))
///         })
///         .build()?;
///     robot.run().await
/// }
/// ```
pub struct Robot {
    shared: Arc<Shared>,
    endpoint: Endpoint,
    callbacks_rx: mpsc::UnboundedReceiver<bool>,
}

impl Robot {
    /// Starts a builder. `endpoint` is `https://host:port`, or `http://host:port` for a plain-text server such as
    /// `kin-robot-dev-server`.
    pub fn builder(
        robot_id: impl Into<String>,
        fleet: impl Into<String>,
        endpoint: impl Into<String>,
    ) -> RobotBuilder {
        RobotBuilder {
            robot_id: robot_id.into(),
            fleet: fleet.into(),
            endpoint: endpoint.into(),
            token: None,
            capabilities: Vec::new(),
            location: String::new(),
            state_dir: None,
            on_restart: OnRestart::default(),
            handlers: HashMap::new(),
            on_pause: None,
            on_resume: None,
            resend_interval: Duration::from_secs(3),
            connect_timeout: Duration::from_secs(10),
            ca_certificate: None,
            tls_domain: None,
            http2_keep_alive: None,
        }
    }

    /// A handle the rest of the application keeps: it sets the robot's reported state and stops the robot.
    pub fn handle(&self) -> RobotHandle {
        RobotHandle {
            shared: self.shared.clone(),
        }
    }

    /// Connects and stays connected until [`RobotHandle::stop`] is called, which gives `Ok(())`, or the server
    /// refuses the robot for good (`UNAUTHENTICATED`, `PERMISSION_DENIED`, `NOT_FOUND`), which gives
    /// [`Error::Refused`]. Every other end of the stream is followed by a new connection.
    ///
    /// When it returns, or its future is dropped, the handlers still running are dropped. Their tasks stay on disk
    /// as running, and the next start treats them as [`OnRestart`] says.
    pub async fn run(self) -> Result<(), Error> {
        let Robot {
            shared,
            endpoint,
            callbacks_rx,
        } = self;
        let callbacks = tokio::spawn(run_callbacks(shared.clone(), callbacks_rx));
        let _guard = RunGuard {
            shared: shared.clone(),
            callbacks: callbacks.abort_handle(),
        };
        let mut stop = shared.stop.subscribe();

        shared.take_up_running_tasks();

        let mut wait = FIRST_WAIT;
        loop {
            if *stop.borrow() {
                return Ok(());
            }
            let mut welcomed = false;
            let end = session(&shared, &endpoint, &mut stop, &mut welcomed).await;
            shared.connected.store(false, Ordering::SeqCst);
            *lock(&shared.link) = None;
            match end {
                End::Stopped => return Ok(()),
                End::Refused(e) => {
                    log::error!("robot {}: {e}; not connecting again", shared.robot_id);
                    return Err(e);
                }
                End::Lost(why) => {
                    if welcomed {
                        wait = FIRST_WAIT;
                    }
                    let pause = jitter(wait);
                    log::info!("robot {}: link lost ({why}); connecting again in {pause:?}", shared.robot_id);
                    tokio::select! {
                        _ = stopped(&mut stop) => return Ok(()),
                        _ = sleep(pause) => {}
                    }
                    wait = (wait * 2).min(LONGEST_WAIT);
                }
            }
        }
    }
}

/// Clone-able access to a [`Robot`] from the rest of the application.
#[derive(Clone)]
pub struct RobotHandle {
    shared: Arc<Shared>,
}

impl RobotHandle {
    /// Sets the robot's current state (position, battery, load) as a JSON object. The library sends it as a `Report`
    /// now if the link is up, and sends the latest one again after each reconnect. Reports are not kept on disk.
    pub fn report(&self, state: Value) {
        let text = state.to_string();
        *lock(&self.shared.report) = Some(text.clone());
        self.shared.send(Body::Report(proto::Report { report_json: text }));
    }

    /// Makes [`Robot::run`] return `Ok(())`. Running handlers are dropped; see [`Robot::run`].
    pub fn stop(&self) {
        self.shared.stop.send_replace(true);
    }

    /// True between a `Welcome` and the end of that stream.
    pub fn is_connected(&self) -> bool {
        self.shared.connected.load(Ordering::SeqCst)
    }

    /// The stored pause state: true after a `PAUSE` until a `RESUME`, across restarts.
    pub fn is_paused(&self) -> bool {
        *self.shared.paused.borrow()
    }
}

struct Running {
    task_id: String,
    abort: AbortHandle,
    cancel: watch::Sender<bool>,
}

pub(crate) struct Shared {
    robot_id: String,
    fleet: String,
    capabilities: Vec<String>,
    location: String,
    auth: Option<MetadataValue<Ascii>>,
    on_restart: OnRestart,
    resend_interval: Duration,
    connect_timeout: Duration,
    handlers: HashMap<String, Handler>,
    on_pause: Option<Callback>,
    on_resume: Option<Callback>,
    store: Mutex<Store>,
    /// The sender of the current stream, set between a `Welcome` and the end of that stream.
    link: Mutex<Option<mpsc::Sender<proto::RobotMessage>>>,
    /// The handlers running now, by idempotency key.
    running: Mutex<HashMap<String, Running>>,
    /// The latest report, as JSON text.
    report: Mutex<Option<String>>,
    paused: watch::Sender<bool>,
    stop: watch::Sender<bool>,
    connected: AtomicBool,
    callbacks: mpsc::UnboundedSender<bool>,
    progress_seq: AtomicU64,
    boot: u64,
}

/// A panic in a handler never happens while one of these locks is held, so a poisoned lock still holds good data.
fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

impl Shared {
    /// Queues a message for the stream. False if the link is down or its queue is full.
    fn send(&self, body: Body) -> bool {
        match lock(&self.link).as_ref() {
            Some(tx) => tx.try_send(proto::RobotMessage { body: Some(body) }).is_ok(),
            None => false,
        }
    }

    fn send_update(&self, u: &Update) -> bool {
        self.send(Body::TaskUpdate(proto::TaskUpdate {
            update_id: u.update_id.clone(),
            task_id: u.task_id.clone(),
            status: match u.status {
                Status::Milestone => proto::task_update::Status::Milestone,
                Status::Done => proto::task_update::Status::Done,
                Status::Failed => proto::task_update::Status::Failed,
                Status::Fault => proto::task_update::Status::Fault,
            } as i32,
            detail_json: u.detail.as_ref().map(Value::to_string).unwrap_or_default(),
        }))
    }

    pub(crate) fn send_progress(&self, task_id: &str, detail: &Value) {
        let n = self.progress_seq.fetch_add(1, Ordering::Relaxed);
        self.send(Body::TaskUpdate(proto::TaskUpdate {
            update_id: format!("{}-p{:x}-{n}", self.robot_id, self.boot),
            task_id: task_id.to_string(),
            status: proto::task_update::Status::Progress as i32,
            detail_json: detail.to_string(),
        }));
    }

    /// Sends a stored update now if no older update of its task is waiting for an acknowledgement. Otherwise it
    /// goes out when that acknowledgement comes.
    fn send_if_due(&self, update: &Update) {
        if lock(&self.store).is_due(update) {
            self.send_update(update);
        }
    }

    pub(crate) fn milestone(&self, key: &str, detail: Value) {
        let stored = lock(&self.store).milestone(key, detail);
        match stored {
            Ok(Some(update)) => self.send_if_due(&update),
            Ok(None) => {}
            Err(e) => log::error!("robot {}: a milestone could not be written and is dropped: {e}", self.robot_id),
        }
    }

    /// Sends the oldest unacknowledged update of each task.
    fn send_outbox(&self) {
        let due = lock(&self.store).due();
        for update in &due {
            if !self.send_update(update) {
                break;
            }
        }
    }

    /// Rule 9: the tasks that were running when the process stopped are run again or answered with `FAULT`.
    fn take_up_running_tasks(self: &Arc<Self>) {
        let left = lock(&self.store).running();
        for record in left {
            if lock(&self.running).contains_key(&record.key) {
                continue;
            }
            let handler = self.handlers.get(&record.capability).cloned();
            match (self.on_restart, handler) {
                (OnRestart::Rerun, Some(handler)) => {
                    log::info!("robot {}: running task {} again after a restart", self.robot_id, record.task_id);
                    self.start(record, handler, true);
                }
                (OnRestart::Rerun, None) => self.finish_now(
                    &record.key,
                    Status::Fault,
                    json!({"error": format!("no handler for capability '{}'", record.capability)}),
                ),
                (OnRestart::Fault, _) => self.finish_now(
                    &record.key,
                    Status::Fault,
                    json!({"error": "the robot restarted while the task was running"}),
                ),
            }
        }
    }

    fn finish_now(&self, key: &str, status: Status, detail: Value) {
        let stored = lock(&self.store).finish(key, status, Some(detail));
        match stored {
            Ok(Some(update)) => self.send_if_due(&update),
            Ok(None) => {}
            Err(e) => log::error!("robot {}: the state directory cannot be written: {e}", self.robot_id),
        }
    }

    /// Runs the handler for a task that is on disk as running.
    fn start(self: &Arc<Self>, record: TaskRecord, handler: Handler, restarted: bool) {
        let (cancel, cancel_rx) = watch::channel(false);
        let task = Task {
            shared: self.clone(),
            key: record.key.clone(),
            id: record.task_id.clone(),
            capability: record.capability,
            input: Arc::new(record.input),
            restarted,
            cancel: cancel_rx,
            paused: self.paused.subscribe(),
        };
        // The handler is called inside the spawned task, so a panic in it is caught there.
        let work = tokio::spawn(async move { handler(task).await });
        lock(&self.running).insert(
            record.key.clone(),
            Running {
                task_id: record.task_id,
                abort: work.abort_handle(),
                cancel,
            },
        );
        let shared = self.clone();
        let key = record.key;
        tokio::spawn(async move {
            let (status, detail) = match work.await {
                Ok(Ok(value)) => (Status::Done, Some(value)),
                Ok(Err(e)) => (if e.failed { Status::Failed } else { Status::Fault }, e.detail),
                // Cancelled by the server, or the robot is stopping: no update.
                Err(e) if e.is_cancelled() => return,
                Err(_) => (Status::Fault, Some(json!({"error": "the handler panicked"}))),
            };
            shared.record_outcome(&key, status, detail).await;
        });
    }

    /// Rule 5 and 6: the final update is on disk before it is sent.
    async fn record_outcome(&self, key: &str, status: Status, detail: Option<Value>) {
        loop {
            let stored = lock(&self.store).finish(key, status, detail.clone());
            match stored {
                Ok(Some(update)) => {
                    lock(&self.running).remove(key);
                    self.send_if_due(&update);
                    return;
                }
                Ok(None) => {
                    lock(&self.running).remove(key);
                    return;
                }
                Err(e) => {
                    log::error!(
                        "robot {}: a task's result could not be written, trying again in 1 s: {e}",
                        self.robot_id
                    );
                    if *self.stop.borrow() {
                        return;
                    }
                    sleep(Duration::from_secs(1)).await;
                }
            }
        }
    }

    fn ack(&self, tx: &mpsc::Sender<proto::RobotMessage>, key: &str) {
        let _ = tx.try_send(proto::RobotMessage {
            body: Some(Body::CommandAck(proto::CommandAck {
                idempotency_key: key.to_string(),
            })),
        });
    }

    fn on_message(self: &Arc<Self>, message: proto::ServerMessage, tx: &mpsc::Sender<proto::RobotMessage>) {
        match message.body {
            Some(server_message::Body::Command(c)) => self.on_command(c, tx),
            Some(server_message::Body::UpdateAck(a)) => {
                let next = lock(&self.store).ack(&a.update_id);
                match next {
                    // The task's next update is due now.
                    Ok(Some(update)) => {
                        self.send_update(&update);
                    }
                    Ok(None) => {}
                    Err(e) => log::error!("robot {}: the state directory cannot be written: {e}", self.robot_id),
                }
            }
            Some(server_message::Body::Welcome(_)) | None => {}
        }
    }

    fn on_command(self: &Arc<Self>, c: proto::Command, tx: &mpsc::Sender<proto::RobotMessage>) {
        let stored = match Kind::try_from(c.kind) {
            Ok(Kind::Assign) => self.on_assign(&c),
            Ok(Kind::Cancel) => self.on_cancel(&c),
            Ok(Kind::Pause) => self.on_control(&c, true),
            Ok(Kind::Resume) => self.on_control(&c, false),
            Ok(Kind::Unspecified) | Err(_) => {
                log::warn!("robot {}: a command of unknown kind {} is acknowledged and not acted on", self.robot_id, c.kind);
                Ok(())
            }
        };
        match stored {
            // Rule 3: every command is acknowledged, once what it changed is on disk.
            Ok(()) => self.ack(tx, &c.idempotency_key),
            // Not acknowledged: the server sends the command again.
            Err(e) => log::error!("robot {}: the state directory cannot be written: {e}", self.robot_id),
        }
    }

    /// Rule 4.
    fn on_assign(self: &Arc<Self>, c: &proto::Command) -> std::io::Result<()> {
        let input = if c.input_json.trim().is_empty() {
            json!({})
        } else {
            serde_json::from_str(&c.input_json).unwrap_or_else(|_| Value::String(c.input_json.clone()))
        };
        let assigned = lock(&self.store).assign(&c.idempotency_key, &c.task_id, &c.capability, input)?;
        match assigned {
            Assigned::New(record) => match self.handlers.get(&c.capability).cloned() {
                Some(handler) => self.start(record, handler, false),
                None => self.finish_now(
                    &record.key,
                    Status::Fault,
                    json!({"error": format!("no handler for capability '{}'", c.capability)}),
                ),
            },
            Assigned::Running | Assigned::Cancelled => {}
            Assigned::Finished(update) => self.send_if_due(&update),
        }
        Ok(())
    }

    /// Rule 7.
    fn on_cancel(&self, c: &proto::Command) -> std::io::Result<()> {
        // The server cancels one attempt with the key "<the ASSIGN's key>/cancel". When that names a task this
        // robot has, only that attempt is cancelled; a later attempt of the same task id is left alone.
        let only_key = c
            .idempotency_key
            .strip_suffix("/cancel")
            .filter(|key| lock(&self.store).has_task(key, &c.task_id));
        let was_running = lock(&self.store).cancel(&c.task_id, only_key)?;
        let mut running = lock(&self.running);
        for key in was_running {
            if let Some(r) = running.remove(&key) {
                log::info!("robot {}: task {} is cancelled", self.robot_id, r.task_id);
                r.cancel.send_replace(true);
                r.abort.abort();
            }
        }
        Ok(())
    }

    /// Rule 8.
    fn on_control(&self, c: &proto::Command, paused: bool) -> std::io::Result<()> {
        let outcome = lock(&self.store).control(&c.idempotency_key, paused)?;
        if outcome == Control::Changed {
            self.paused.send_replace(paused);
            let _ = self.callbacks.send(paused);
        }
        Ok(())
    }

    fn hello(&self) -> proto::RobotMessage {
        let (held_task_ids, paused) = {
            let store = lock(&self.store);
            (store.held_task_ids(), store.paused())
        };
        proto::RobotMessage {
            body: Some(Body::Hello(proto::Hello {
                robot_id: self.robot_id.clone(),
                fleet: self.fleet.clone(),
                capabilities: self.capabilities.clone(),
                location: self.location.clone(),
                client: CLIENT.to_string(),
                held_task_ids,
                paused,
            })),
        }
    }

    /// Drops every running handler without an update, as when the robot stops.
    fn drop_handlers(&self) {
        for (_, r) in lock(&self.running).drain() {
            r.abort.abort();
        }
    }
}

struct RunGuard {
    shared: Arc<Shared>,
    callbacks: AbortHandle,
}

impl Drop for RunGuard {
    fn drop(&mut self) {
        self.shared.connected.store(false, Ordering::SeqCst);
        *lock(&self.shared.link) = None;
        self.shared.drop_handlers();
        self.callbacks.abort();
    }
}

/// Runs the pause and resume callbacks one at a time, in the order the commands came.
async fn run_callbacks(shared: Arc<Shared>, mut rx: mpsc::UnboundedReceiver<bool>) {
    while let Some(paused) = rx.recv().await {
        let callback = if paused { &shared.on_pause } else { &shared.on_resume };
        if let Some(callback) = callback.clone() {
            // Spawned so a panic in the callback does not end this loop.
            if tokio::spawn(async move { callback().await }).await.is_err() {
                log::error!("robot {}: the {} callback panicked", shared.robot_id, if paused { "pause" } else { "resume" });
            }
        }
    }
}

enum End {
    Stopped,
    Refused(Error),
    Lost(String),
}

fn ended(status: tonic::Status) -> End {
    let reason = match status.code() {
        Code::Unauthenticated => Refusal::Unauthenticated,
        Code::PermissionDenied => Refusal::Retired,
        Code::NotFound => Refusal::NoSuchFleet,
        code => return End::Lost(format!("{code:?}: {}", status.message())),
    };
    End::Refused(Error::Refused {
        reason,
        message: status.message().to_string(),
    })
}

async fn stopped(stop: &mut watch::Receiver<bool>) {
    if stop.wait_for(|s| *s).await.is_err() {
        std::future::pending::<()>().await;
    }
}

/// One stream, from connecting to its end. Rules 1, 2, 3, 5 and 10.
async fn session(
    shared: &Arc<Shared>,
    endpoint: &Endpoint,
    stop: &mut watch::Receiver<bool>,
    welcomed: &mut bool,
) -> End {
    let channel = tokio::select! {
        _ = stopped(stop) => return End::Stopped,
        r = endpoint.connect() => match r {
            Ok(channel) => channel,
            Err(e) => return End::Lost(format!("could not connect: {e}")),
        },
    };
    let mut client = RobotLinkClient::new(channel);

    let (tx, rx) = mpsc::channel(SEND_QUEUE);
    let _ = tx.try_send(shared.hello());
    let mut request = Request::new(ReceiverStream::new(rx));
    if let Some(auth) = &shared.auth {
        request.metadata_mut().insert("authorization", auth.clone());
    }

    // The server answers Hello with Welcome, or ends the stream with the reason it refused the robot.
    let greeting = async {
        let mut inbound = client.connect(request).await?.into_inner();
        let first = inbound.message().await?;
        Ok::<_, tonic::Status>((inbound, first))
    };
    let (mut inbound, first) = tokio::select! {
        _ = stopped(stop) => return End::Stopped,
        r = timeout(shared.connect_timeout, greeting) => match r {
            Ok(Ok(pair)) => pair,
            Ok(Err(status)) => return ended(status),
            Err(_) => return End::Lost("no Welcome in time".into()),
        },
    };
    let heartbeat_ms = match first.and_then(|m| m.body) {
        Some(server_message::Body::Welcome(w)) => w.heartbeat_interval_ms,
        Some(_) => return End::Lost("the server's first message was not Welcome".into()),
        None => return End::Lost("the stream ended before Welcome".into()),
    };
    *welcomed = true;
    let every = Duration::from_millis(if heartbeat_ms > 0 { heartbeat_ms as u64 } else { 1000 });
    log::info!("robot {}: connected, heartbeat every {every:?}", shared.robot_id);

    *lock(&shared.link) = Some(tx.clone());
    shared.connected.store(true, Ordering::SeqCst);
    let report = lock(&shared.report).clone();
    if let Some(report_json) = report {
        shared.send(Body::Report(proto::Report { report_json }));
    }
    shared.send_outbox();

    let mut heartbeat = interval_at(Instant::now() + every, every);
    heartbeat.set_missed_tick_behavior(MissedTickBehavior::Delay);
    let mut resend = interval_at(Instant::now() + shared.resend_interval, shared.resend_interval);
    resend.set_missed_tick_behavior(MissedTickBehavior::Delay);

    loop {
        tokio::select! {
            _ = stopped(stop) => return End::Stopped,
            _ = heartbeat.tick() => {
                let beat = proto::RobotMessage { body: Some(Body::Heartbeat(proto::Heartbeat {})) };
                if tx.try_send(beat).is_err() {
                    return End::Lost("nothing can be written to the stream".into());
                }
            }
            _ = resend.tick() => shared.send_outbox(),
            message = inbound.next() => match message {
                Some(Ok(message)) => shared.on_message(message, &tx),
                Some(Err(status)) => return ended(status),
                None => return End::Lost("the server ended the stream".into()),
            },
        }
    }
}

fn random() -> u64 {
    RandomState::new().build_hasher().finish()
}

/// The wait with up to a fifth taken off or added, so robots that lost the link together do not come back together.
fn jitter(wait: Duration) -> Duration {
    let unit = (random() % 10_000) as f64 / 10_000.0;
    wait.mul_f64(0.8 + 0.4 * unit)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn jitter_stays_within_a_fifth() {
        for _ in 0..200 {
            let j = jitter(Duration::from_secs(10));
            assert!(j >= Duration::from_secs(8) && j <= Duration::from_secs(12), "{j:?}");
        }
    }

    #[test]
    fn build_refuses_bad_options() {
        let no_dir = Robot::builder("r", "amr", "http://127.0.0.1:1").build();
        assert!(matches!(no_dir, Err(Error::Config(_))));
        let dir = std::env::temp_dir().join(format!("kin-robot-build-{}", std::process::id()));
        let bad_url = Robot::builder("r", "amr", "127.0.0.1:1").state_dir(&dir).build();
        assert!(matches!(bad_url, Err(Error::Config(_))));
        let no_id = Robot::builder(" ", "amr", "http://127.0.0.1:1").state_dir(&dir).build();
        assert!(matches!(no_id, Err(Error::Config(_))));
        let bad_token = Robot::builder("r", "amr", "http://127.0.0.1:1").token("a\nb").state_dir(&dir).build();
        assert!(matches!(bad_token, Err(Error::Config(_))));
        let ca_on_plain = Robot::builder("r", "amr", "http://127.0.0.1:1").ca_certificate("x").state_dir(&dir).build();
        assert!(matches!(ca_on_plain, Err(Error::Config(_))));
        assert!(Robot::builder("r", "amr", "http://127.0.0.1:1").state_dir(&dir).build().is_ok());
        let _ = std::fs::remove_dir_all(&dir);
    }
}
