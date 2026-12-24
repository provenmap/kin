package com.provenmap.durableagents.trigger;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.BitSet;

/**
 * A five-field cron expression (minute hour day-of-month month day-of-week), in UTC. Each field takes
 * {@code *}, a number, a range {@code a-b}, a step {@code *}{@code /n} or {@code a-b/n}, or a comma list of these.
 * Day of week is 0-6 with 0 = Sunday (7 is also Sunday). As in classic cron, when both day fields are restricted
 * a day matches if either does.
 */
public final class Cron {

    private final BitSet minutes, hours, days, months, weekdays;
    private final boolean anyDay, anyWeekday;

    private Cron(BitSet minutes, BitSet hours, BitSet days, BitSet months, BitSet weekdays, boolean anyDay, boolean anyWeekday) {
        this.minutes = minutes;
        this.hours = hours;
        this.days = days;
        this.months = months;
        this.weekdays = weekdays;
        this.anyDay = anyDay;
        this.anyWeekday = anyWeekday;
    }

    public static Cron parse(String expr) {
        String[] f = expr == null ? new String[0] : expr.trim().split("\\s+");
        if (f.length != 5) throw new IllegalArgumentException("A cron expression has five fields: " + expr);
        BitSet wd = field(f[4], 0, 7, expr);
        if (wd.get(7)) wd.set(0);
        return new Cron(field(f[0], 0, 59, expr), field(f[1], 0, 23, expr), field(f[2], 1, 31, expr),
                field(f[3], 1, 12, expr), wd, f[2].equals("*"), f[4].equals("*"));
    }

    private static BitSet field(String s, int min, int max, String expr) {
        BitSet bits = new BitSet(max + 1);
        for (String part : s.split(",")) {
            int step = 1;
            String range = part;
            int slash = part.indexOf('/');
            if (slash >= 0) {
                step = Integer.parseInt(part.substring(slash + 1));
                range = part.substring(0, slash);
                if (step < 1) throw new IllegalArgumentException("Bad step in " + expr);
            }
            int lo, hi;
            if (range.equals("*")) {
                lo = min;
                hi = max;
            } else if (range.contains("-")) {
                String[] ab = range.split("-");
                lo = Integer.parseInt(ab[0]);
                hi = Integer.parseInt(ab[1]);
            } else {
                lo = Integer.parseInt(range);
                hi = slash >= 0 ? max : lo;
            }
            if (lo < min || hi > max || lo > hi) throw new IllegalArgumentException("Out of range: " + part + " in " + expr);
            for (int i = lo; i <= hi; i += step) bits.set(i);
        }
        return bits;
    }

    /** The first matching minute strictly after {@code t}. */
    public Instant next(Instant t) {
        ZonedDateTime z = t.atZone(ZoneOffset.UTC).truncatedTo(ChronoUnit.MINUTES).plusMinutes(1);
        ZonedDateTime limit = z.plusYears(5);
        while (z.isBefore(limit)) {
            if (!months.get(z.getMonthValue())) {
                z = z.withDayOfMonth(1).withHour(0).withMinute(0).plusMonths(1);
                continue;
            }
            if (!dayMatches(z)) {
                z = z.withHour(0).withMinute(0).plusDays(1);
                continue;
            }
            if (!hours.get(z.getHour())) {
                z = z.withMinute(0).plusHours(1);
                continue;
            }
            if (!minutes.get(z.getMinute())) {
                z = z.plusMinutes(1);
                continue;
            }
            return z.toInstant();
        }
        throw new IllegalStateException("No time matches the cron expression within five years");
    }

    private boolean dayMatches(ZonedDateTime z) {
        boolean d = days.get(z.getDayOfMonth());
        boolean w = weekdays.get(z.getDayOfWeek().getValue() % 7);
        if (anyDay && anyWeekday) return true;
        if (anyDay) return w;
        if (anyWeekday) return d;
        return d || w;
    }
}
