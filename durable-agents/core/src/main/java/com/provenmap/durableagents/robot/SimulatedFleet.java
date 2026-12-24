package com.provenmap.durableagents.robot;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.json.Json;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Robots in memory, for tests and the demo. Each one moves while it works, reports its position, finishes a task
 * after {@code workTime}, and can be told to fault, go offline and come back. Reports made while offline are
 * delivered on reconnect, so the robot entity sees late and repeated updates as it would from a real fleet.
 */
public final class SimulatedFleet implements FleetConnector<SimulatedFleet.Report> {

    /** One report: a position, or an update about a task. */
    public record Report(String kind, double x, double y, int battery, String taskId, String status, String detail) {

        static Report position(double x, double y, int battery) {
            return new Report("position", x, y, battery, null, null, null);
        }

        static Report task(String taskId, String status, String detail, double x, double y, int battery) {
            return new Report("task", x, y, battery, taskId, status, detail);
        }
    }

    /** What the library keeps as the robot's current state. */
    public record SimState(double x, double y, int battery, String taskId, String status) {}

    /** The robot type for these robots. Register it with {@code DurableAgents.Builder.fleet(fleet.type(), fleet)}. */
    public static final RobotType<SimState, Report> TYPE = new RobotType<>() {
        @Override public String name() { return "simulated"; }
        @Override public Class<SimState> stateClass() { return SimState.class; }
        @Override public Class<Report> reportClass() { return Report.class; }
        @Override public SimState initialState() { return new SimState(0, 0, 100, null, "idle"); }

        @Override
        public SimState apply(SimState s, Report r) {
            if ("task".equals(r.kind())) {
                boolean ended = Set.of("DONE", "FAILED", "FAULT").contains(r.status());
                return new SimState(r.x(), r.y(), r.battery(), ended ? null : r.taskId(), r.status().toLowerCase());
            }
            return new SimState(r.x(), r.y(), r.battery(), s.taskId(), s.status());
        }

        @Override
        public Optional<TaskUpdate> taskUpdate(Report r) {
            if (!"task".equals(r.kind())) return Optional.empty();
            JsonNode detail = r.detail() == null ? null : Json.object().put("detail", r.detail()).put("x", r.x()).put("y", r.y());
            return Optional.of(new TaskUpdate(r.taskId(), TaskUpdate.Status.valueOf(r.status()), detail));
        }

        @Override
        public boolean canTake(SimState s, String capability, JsonNode input) {
            return s.battery() >= 10;
        }
    };

    private final List<RobotInfo> robots;
    private final Duration workTime;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "simulated-fleet");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Bot> bots = new ConcurrentHashMap<>();
    private volatile Listener<Report> listener;

    private static final List<SimulatedFleet> ALL = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** The simulated fleet that has this robot, for demo controls such as the dev viewer's fault button. */
    public static Optional<SimulatedFleet> withRobot(String robotId) {
        return ALL.stream().filter(f -> f.bots.containsKey(robotId)).findFirst();
    }

    private static final class Bot {
        volatile boolean online = true;
        volatile boolean faultNext = false;
        volatile double x, y;
        volatile int battery = 100;
        volatile String taskId;
        volatile ScheduledFuture<?> job;
        volatile Report lastTaskReport;
        final Set<String> keys = ConcurrentHashMap.newKeySet();
        final List<Report> buffered = new ArrayList<>();
    }

    /**
     * @param telemetryEvery how often each online robot reports its position; null for never
     */
    public SimulatedFleet(List<RobotInfo> robots, Duration workTime, Duration telemetryEvery) {
        this.robots = List.copyOf(robots);
        this.workTime = workTime;
        int i = 0;
        for (RobotInfo r : robots) {
            Bot b = new Bot();
            b.x = i * 2.0;
            b.y = 0;
            bots.put(r.id(), b);
            i++;
        }
        ALL.add(this);
        if (telemetryEvery != null) {
            timer.scheduleAtFixedRate(() -> {
                for (Map.Entry<String, Bot> e : bots.entrySet()) {
                    Bot b = e.getValue();
                    if (b.taskId != null) b.x += 0.5;
                    report(e.getKey(), Report.position(b.x, b.y, b.battery));
                }
            }, telemetryEvery.toMillis(), telemetryEvery.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    public RobotType<SimState, Report> type() {
        return TYPE;
    }

    @Override
    public List<RobotInfo> robots() {
        return robots;
    }

    @Override
    public void subscribe(Listener<Report> l) {
        this.listener = l;
        for (String id : bots.keySet()) l.onConnection(id, true);
    }

    @Override
    public CompletionStage<Void> send(RobotCommand cmd) {
        Bot b = bots.get(cmd.robotId());
        if (b == null) return CompletableFuture.failedFuture(new IllegalArgumentException("No robot " + cmd.robotId()));
        if (!b.online) return CompletableFuture.failedFuture(new IllegalStateException("Robot " + cmd.robotId() + " is offline"));
        if (!b.keys.add(cmd.idempotencyKey())) return CompletableFuture.completedFuture(null);
        switch (cmd.kind()) {
            case ASSIGN -> start(cmd.robotId(), b, cmd.taskId());
            case CANCEL -> {
                if (cmd.taskId().equals(b.taskId)) {
                    if (b.job != null) b.job.cancel(false);
                    b.taskId = null;
                }
            }
            case PAUSE -> { }
        }
        return CompletableFuture.completedFuture(null);
    }

    private void start(String id, Bot b, String taskId) {
        b.taskId = taskId;
        report(id, Report.task(taskId, "PROGRESS", "started", b.x, b.y, b.battery));
        long half = Math.max(1, workTime.toMillis() / 2);
        b.job = timer.schedule(() -> {
            if (!taskId.equals(b.taskId)) return;
            if (b.faultNext) {
                b.faultNext = false;
                b.taskId = null;
                report(id, Report.task(taskId, "FAULT", "drive fault", b.x, b.y, b.battery));
                return;
            }
            b.x += 1;
            report(id, Report.task(taskId, "PROGRESS", "halfway", b.x, b.y, b.battery));
            b.job = timer.schedule(() -> {
                if (!taskId.equals(b.taskId)) return;
                if (b.faultNext) {
                    b.faultNext = false;
                    b.taskId = null;
                    report(id, Report.task(taskId, "FAULT", "drive fault", b.x, b.y, b.battery));
                    return;
                }
                b.x += 1;
                b.battery = Math.max(0, b.battery - 3);
                b.taskId = null;
                report(id, Report.task(taskId, "DONE", "shelved", b.x, b.y, b.battery));
            }, half, TimeUnit.MILLISECONDS);
        }, half, TimeUnit.MILLISECONDS);
    }

    private void report(String id, Report r) {
        Bot b = bots.get(id);
        if ("task".equals(r.kind())) b.lastTaskReport = r;
        if (!b.online) {
            synchronized (b.buffered) {
                b.buffered.add(r);
            }
            return;
        }
        Listener<Report> l = listener;
        if (l != null) l.onReport(id, r);
    }

    /** The robot's current or next task faults instead of finishing. */
    public void faultNext(String robotId) {
        bots.get(robotId).faultNext = true;
    }

    public void goOffline(String robotId) {
        bots.get(robotId).online = false;
        Listener<Report> l = listener;
        if (l != null) l.onConnection(robotId, false);
    }

    /** Back online: the connection is reported, then any reports made while offline. */
    public void comeOnline(String robotId) {
        Bot b = bots.get(robotId);
        b.online = true;
        Listener<Report> l = listener;
        if (l == null) return;
        l.onConnection(robotId, true);
        List<Report> pending;
        synchronized (b.buffered) {
            pending = new ArrayList<>(b.buffered);
            b.buffered.clear();
        }
        for (Report r : pending) l.onReport(robotId, r);
    }

    /** Sends the last task update again, as a fleet might after a reconnect. */
    public void repeatLastTaskReport(String robotId) {
        Bot b = bots.get(robotId);
        if (b.lastTaskReport != null) report(robotId, b.lastTaskReport);
    }

    /** Sends {@code n} position reports at once. */
    public void burstPositions(String robotId, int n) {
        Bot b = bots.get(robotId);
        for (int i = 0; i < n; i++) {
            b.y += 0.01;
            report(robotId, Report.position(b.x, b.y, b.battery));
        }
    }

    public boolean online(String robotId) {
        return bots.get(robotId).online;
    }

    public void stop() {
        ALL.remove(this);
        timer.shutdownNow();
    }
}
