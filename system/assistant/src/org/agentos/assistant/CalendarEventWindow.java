package org.agentos.assistant;

import java.util.List;

/**
 * When an upcoming calendar instance becomes a `calendar` proactive event, and when to look again.
 * Pure timing, no Android types, so it is tested on the host.
 *
 * <p>An instance is due once it starts within {@link #LEAD_MS} (15 minutes) and has not started yet.
 * The next scan is set to the moment the next instance enters that window, so a meeting is normally
 * announced 15 minutes ahead and never later than its start; a scan at most every 30 minutes picks up
 * newly added meetings. The task service deduplicates by event ID and start time, so a repeated scan
 * announces a meeting once.
 */
final class CalendarEventWindow {
    static final long LEAD_MS = 15 * 60_000L, MAX_SLEEP_MS = 30 * 60_000L, MIN_SLEEP_MS = 60_000L, LOOKAHEAD_MS = 24 * 3_600_000L;

    record Instance(long eventId, long begin, boolean allDay, boolean declined) {}

    private CalendarEventWindow() {}

    /** All-day entries have no meeting time to approach, and declined meetings are not the user's. */
    static boolean eligible(Instance instance) { return !instance.allDay() && !instance.declined(); }

    static boolean due(Instance instance, long now) {
        return eligible(instance) && instance.begin() >= now && instance.begin() <= now + LEAD_MS;
    }

    static long nextScan(List<Instance> upcoming, long now) {
        long next = now + MAX_SLEEP_MS;
        for (Instance instance : upcoming)
            if (eligible(instance) && instance.begin() > now + LEAD_MS) next = Math.min(next, instance.begin() - LEAD_MS);
        return Math.max(next, now + MIN_SLEEP_MS);
    }
}
