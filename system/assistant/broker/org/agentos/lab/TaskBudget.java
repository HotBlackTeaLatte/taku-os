package org.agentos.lab;

import java.util.concurrent.TimeUnit;

/**
 * Wall-clock budget for one task turn. Execution time stops counting while the turn waits for
 * the user to answer a question; each wait has its own limit. Streaming, tool calls and the
 * answer itself never renew either budget. Pure: the caller passes the monotonic clock.
 */
final class TaskBudget {
    static final long EXECUTION_LIMIT_NANOS = TimeUnit.MINUTES.toNanos(15);
    static final long QUESTION_LIMIT_NANOS = TimeUnit.MINUTES.toNanos(30);

    enum Outcome { RUNNING, EXECUTION_EXPIRED, QUESTION_EXPIRED }

    private final long executionLimit, questionLimit;
    private long executed, countedSince, waitingSince;
    private boolean waiting;

    TaskBudget(long now) { this(now, EXECUTION_LIMIT_NANOS, QUESTION_LIMIT_NANOS); }

    TaskBudget(long now, long executionLimit, long questionLimit) {
        this.executionLimit = executionLimit;
        this.questionLimit = questionLimit;
        countedSince = now;
    }

    /** Records whether the turn is waiting for the user at [now], then reports the budget state. */
    Outcome observe(long now, boolean waitingForUser) {
        if (waitingForUser && !waiting) {
            executed += now - countedSince;
            waiting = true;
            waitingSince = now;
        } else if (!waitingForUser && waiting) {
            waiting = false;
            countedSince = now;
        }
        if (waiting) return now - waitingSince > questionLimit ? Outcome.QUESTION_EXPIRED : Outcome.RUNNING;
        return executed + (now - countedSince) > executionLimit ? Outcome.EXECUTION_EXPIRED : Outcome.RUNNING;
    }

    boolean waiting() { return waiting; }

    /** Execution time left at [now], excluding time spent waiting for answers. */
    long executionLeftNanos(long now) {
        long used = executed + (waiting ? 0 : now - countedSince);
        return Math.max(0, executionLimit - used);
    }

    /** Time left to answer the current question at [now], or -1 when nothing is asked. */
    long questionLeftNanos(long now) {
        return waiting ? Math.max(0, questionLimit - (now - waitingSince)) : -1;
    }
}
