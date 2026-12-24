package com.provenmap.durableagents.trigger;

import java.time.Duration;
import java.util.Objects;

/**
 * Starts a workflow or an agent session when an event is published or a schedule comes due.
 *
 * <pre>{@code
 * Trigger.onEvent("parcel-received").startWorkflow("return-request")
 *     .instanceId("'return-' & key").input("payload").build();
 * Trigger.every(Duration.ofMinutes(2)).named("stock-check").startWorkflow("stock-check").build();
 * Trigger.cron("0 2 * * *").named("nightly-report").startSession("reporter").build();
 * }</pre>
 *
 * Triggers are defined in code and registered on every node, as agents are. Starts are idempotent: an event
 * trigger's instance id comes from the event (default {@code <name>|<key>}), and a schedule's is
 * {@code <name>|<scheduled time>}, so the same event or the same run never starts twice.
 *
 * @param idExpression    expression for the instance or session id, over {@code {event, key, payload}} for events and
 *                        {@code {schedule}} for schedules; null for the default
 * @param inputExpression expression for the input; null means the event's payload, or {@code {scheduledAt}}
 */
public record Trigger(String name, Kind kind, String eventType, Duration every, String cron, Target target,
                      String targetName, String idExpression, String inputExpression, String subjectExpression,
                      MissedRuns missedRuns) {

    public enum Kind { EVENT, SCHEDULE }

    public enum Target { WORKFLOW, SESSION }

    /** What a schedule does about runs that came due while the cluster was down. */
    public enum MissedRuns {
        /** Do not run them; wait for the next scheduled time. */
        SKIP,
        /** Run once now for the latest missed time, then keep to the schedule. */
        RUN_ONCE
    }

    public Trigger {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(target, "a trigger must start a workflow or a session");
        Objects.requireNonNull(targetName, "targetName");
        if (kind == Kind.SCHEDULE && every == null && cron == null) throw new IllegalArgumentException("A schedule needs every or cron");
        if (kind == Kind.SCHEDULE && cron != null) Cron.parse(cron);
        if (every != null && (every.isZero() || every.isNegative())) throw new IllegalArgumentException("every must be positive");
        if (name.contains("|")) throw new IllegalArgumentException("A trigger name cannot contain '|'");
    }

    public static Builder onEvent(String eventType) {
        return new Builder(Kind.EVENT, eventType, null, null);
    }

    public static Builder every(Duration interval) {
        return new Builder(Kind.SCHEDULE, null, interval, null);
    }

    /** A five-field cron expression in UTC: minute hour day-of-month month day-of-week. */
    public static Builder cron(String expression) {
        return new Builder(Kind.SCHEDULE, null, null, expression);
    }

    public static final class Builder {
        private final Kind kind;
        private final String eventType;
        private final Duration every;
        private final String cron;
        private String name;
        private Target target;
        private String targetName;
        private String id;
        private String input;
        private String subject;
        private MissedRuns missed = MissedRuns.SKIP;

        private Builder(Kind kind, String eventType, Duration every, String cron) {
            this.kind = kind;
            this.eventType = eventType;
            this.every = every;
            this.cron = cron;
        }

        public Builder named(String n) { this.name = n; return this; }

        public Builder startWorkflow(String workflowId) { this.target = Target.WORKFLOW; this.targetName = workflowId; return this; }

        public Builder startSession(String agentType) { this.target = Target.SESSION; this.targetName = agentType; return this; }

        /** Expression for the workflow instance id. */
        public Builder instanceId(String expression) { this.id = expression; return this; }

        /** Expression for the session id (same as {@link #instanceId}). */
        public Builder sessionId(String expression) { this.id = expression; return this; }

        public Builder input(String expression) { this.input = expression; return this; }

        /** Expression for the data subject id, so payloads can be erased by it. */
        public Builder subject(String expression) { this.subject = expression; return this; }

        public Builder missedRuns(MissedRuns m) { this.missed = m; return this; }

        public Trigger build() {
            String n = name != null ? name
                    : kind == Kind.EVENT ? eventType + "->" + targetName
                    : targetName + "@" + (cron != null ? cron.replace(' ', '_') : every.toString());
            return new Trigger(n, kind, eventType, every, cron, target, targetName, id, input, subject, missed);
        }
    }
}
