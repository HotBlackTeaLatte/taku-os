package org.agentos.lab;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.BitSet;
import java.util.List;

/**
 * Standard five-field cron (minute hour day-of-month month day-of-week) evaluated on the wall clock
 * of one IANA zone. Numbers, `*`, ranges, lists and steps only; day 0 and 7 are both Sunday. When
 * both day fields are restricted either may match (classic cron). A local minute that a daylight
 * saving jump skips never fires; a repeated local hour fires only on its first occurrence.
 */
final class ProactiveCron {
    private static final long SEARCH_DAYS = 5L * 366;
    final String expression;
    final ZoneId zone;
    private final BitSet minutes, hours, days, months, weekdays;
    private final boolean anyDay, anyWeekday;

    private ProactiveCron(String expression, ZoneId zone, BitSet minutes, BitSet hours, BitSet days, BitSet months,
            BitSet weekdays, boolean anyDay, boolean anyWeekday) {
        this.expression = expression; this.zone = zone; this.minutes = minutes; this.hours = hours; this.days = days;
        this.months = months; this.weekdays = weekdays; this.anyDay = anyDay; this.anyWeekday = anyWeekday;
    }

    static ProactiveCron parse(String expression, String timeZone) {
        if (expression == null) throw new IllegalArgumentException("EVENT_CRON_INVALID");
        String trimmed = expression.trim();
        if (trimmed.isEmpty() || trimmed.length() > 120) throw new IllegalArgumentException("EVENT_CRON_INVALID");
        List<String> fields = List.of(trimmed.split("\\s+"));
        if (fields.size() != 5) throw new IllegalArgumentException("EVENT_CRON_INVALID");
        ZoneId zone;
        try { zone = ZoneId.of(timeZone); }
        catch (Exception invalid) { throw new IllegalArgumentException("EVENT_TIMEZONE_INVALID"); }
        BitSet weekdays = field(fields.get(4), 0, 7);
        if (weekdays.get(7)) { weekdays.set(0); weekdays.clear(7); }
        ProactiveCron cron = new ProactiveCron(String.join(" ", fields), zone, field(fields.get(0), 0, 59), field(fields.get(1), 0, 23),
                field(fields.get(2), 1, 31), field(fields.get(3), 1, 12), weekdays, fields.get(2).equals("*"), fields.get(4).equals("*"));
        if (cron.next(Instant.EPOCH.plus(1, ChronoUnit.DAYS).toEpochMilli()) < 0
                && cron.next(Instant.parse("2028-01-01T00:00:00Z").toEpochMilli()) < 0)
            throw new IllegalArgumentException("EVENT_CRON_NEVER_FIRES");
        return cron;
    }

    private static BitSet field(String text, int min, int max) {
        BitSet values = new BitSet(max + 1);
        for (String part : text.split(",", -1)) {
            if (part.isEmpty()) throw new IllegalArgumentException("EVENT_CRON_INVALID");
            int step = 1;
            String range = part;
            int slash = part.indexOf('/');
            if (slash >= 0) {
                step = number(part.substring(slash + 1), 1, max - min + 1);
                range = part.substring(0, slash);
            }
            int from, to;
            if (range.equals("*")) { from = min; to = max; }
            else {
                int dash = range.indexOf('-');
                if (dash > 0) { from = number(range.substring(0, dash), min, max); to = number(range.substring(dash + 1), min, max); }
                else { from = number(range, min, max); to = slash >= 0 ? max : from; }
            }
            if (from > to) throw new IllegalArgumentException("EVENT_CRON_INVALID");
            for (int value = from; value <= to; value += step) values.set(value);
        }
        return values;
    }

    private static int number(String text, int min, int max) {
        if (text.isEmpty() || text.length() > 2) throw new IllegalArgumentException("EVENT_CRON_INVALID");
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) < '0' || text.charAt(i) > '9') throw new IllegalArgumentException("EVENT_CRON_INVALID");
        int value = Integer.parseInt(text);
        if (value < min || value > max) throw new IllegalArgumentException("EVENT_CRON_INVALID");
        return value;
    }

    private boolean dayMatches(LocalDate date) {
        boolean day = days.get(date.getDayOfMonth()), weekday = weekdays.get(date.getDayOfWeek().getValue() % 7);
        if (anyDay && anyWeekday) return true;
        if (anyDay) return weekday;
        if (anyWeekday) return day;
        return day || weekday;
    }

    /** The first scheduled instant strictly after {@code afterMillis}, or -1 when none falls within five years. */
    long next(long afterMillis) {
        Instant after = Instant.ofEpochMilli(afterMillis);
        LocalDateTime start = LocalDateTime.ofInstant(after, zone).truncatedTo(ChronoUnit.MINUTES);
        // A repeated hour can map a later local time to an earlier instant; look one day back as well.
        LocalDate date = start.toLocalDate().minusDays(1);
        for (long n = 0; n <= SEARCH_DAYS; n++, date = date.plusDays(1)) {
            if (!months.get(date.getMonthValue()) || !dayMatches(date)) continue;
            for (int hour = hours.nextSetBit(0); hour >= 0; hour = hours.nextSetBit(hour + 1))
                for (int minute = minutes.nextSetBit(0); minute >= 0; minute = minutes.nextSetBit(minute + 1)) {
                    LocalDateTime local = LocalDateTime.of(date, LocalTime.of(hour, minute));
                    List<ZoneOffset> offsets = zone.getRules().getValidOffsets(local);
                    if (offsets.isEmpty()) continue;
                    Instant candidate = local.toInstant(offsets.get(0));
                    if (candidate.isAfter(after)) return candidate.toEpochMilli();
                }
        }
        return -1;
    }
}
