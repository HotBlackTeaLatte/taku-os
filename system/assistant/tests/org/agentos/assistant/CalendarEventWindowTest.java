package org.agentos.assistant;

import java.util.List;

/** When the `calendar` event source announces a meeting and when it scans again. */
public final class CalendarEventWindowTest {
    private static int checks;
    static final long MIN = 60_000L, NOW = 1_764_723_600_000L;

    static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    static CalendarEventWindow.Instance at(long minutes) { return new CalendarEventWindow.Instance(minutes, NOW + minutes * MIN, false, false); }

    public static void main(String[] args) {
        check(CalendarEventWindow.due(at(15), NOW) && CalendarEventWindow.due(at(10), NOW) && CalendarEventWindow.due(at(0), NOW), "Due from 15 minutes before until the start");
        check(!CalendarEventWindow.due(at(16), NOW), "Not yet 16 minutes before");
        check(!CalendarEventWindow.due(at(-1), NOW), "Not after the start");
        check(!CalendarEventWindow.due(new CalendarEventWindow.Instance(1, NOW + 5 * MIN, true, false), NOW), "All-day entries are not meetings");
        check(!CalendarEventWindow.due(new CalendarEventWindow.Instance(1, NOW + 5 * MIN, false, true), NOW), "Declined meetings are skipped");
        // The next scan lands when the next meeting enters the 15-minute window.
        check(CalendarEventWindow.nextScan(List.of(at(40)), NOW) == NOW + 25 * MIN, "Scan exactly 15 minutes before the next meeting");
        check(CalendarEventWindow.nextScan(List.of(at(5), at(20), at(90)), NOW) == NOW + 5 * MIN, "Meetings already inside the window do not pull the scan earlier");
        check(CalendarEventWindow.nextScan(List.of(), NOW) == NOW + 30 * MIN, "Idle calendars are rescanned every 30 minutes for new meetings");
        check(CalendarEventWindow.nextScan(List.of(at(300)), NOW) == NOW + 30 * MIN, "Far meetings still allow the 30-minute rescan");
        check(CalendarEventWindow.nextScan(List.of(new CalendarEventWindow.Instance(1, NOW + 15 * MIN + 10_000, false, false)), NOW) == NOW + MIN, "Never sooner than one minute");
        check(CalendarEventWindow.nextScan(List.of(new CalendarEventWindow.Instance(1, NOW + 40 * MIN, true, false)), NOW) == NOW + 30 * MIN, "All-day entries do not schedule scans");
        // Every meeting is seen inside its window by some scan: walk a day of scans.
        long[] meetings = {NOW + 17 * MIN, NOW + 31 * MIN, NOW + 32 * MIN, NOW + 200 * MIN, NOW + 1000 * MIN};
        java.util.Set<Long> announced = new java.util.HashSet<>();
        long t = NOW;
        while (t < NOW + 1440 * MIN) {
            java.util.List<CalendarEventWindow.Instance> upcoming = new java.util.ArrayList<>();
            for (long m : meetings) if (m >= t - MIN) upcoming.add(new CalendarEventWindow.Instance(m, m, false, false));
            for (CalendarEventWindow.Instance i : upcoming) if (CalendarEventWindow.due(i, t)) {
                check(i.begin() - t >= 10 * MIN || announced.contains(i.begin()), "First announcement is 10-15 minutes ahead");
                announced.add(i.begin());
            }
            t = CalendarEventWindow.nextScan(upcoming, t);
        }
        check(announced.size() == meetings.length, "Every meeting was announced");
        System.out.println("CalendarEventWindowTest: " + checks + " checks passed");
    }
}
