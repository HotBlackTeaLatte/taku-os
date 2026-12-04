package org.agentos.lab;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Deadlines for unanswered ask_user / confirm_action cards. They run on elapsed real time, which
 * keeps counting while the phone sleeps, so a card asked before the screen locked still expires
 * 30 minutes later however long the device slept.
 */
final class QuestionClock {
    static final long LIMIT_MS = TimeUnit.MINUTES.toMillis(30);
    /** Host tests shorten the limit and drive the clock. */
    static long limitMs = LIMIT_MS;
    static LongSupplier now = QuestionClock::elapsed;

    private QuestionClock() {}

    private static boolean hostJvm;

    private static long elapsed() {
        if (!hostJvm) try {
            return android.os.SystemClock.elapsedRealtime();
        } catch (RuntimeException | LinkageError hostStub) {
            // Host tests link android.jar stubs; the device always has the real clock.
            hostJvm = true;
        }
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }
}
