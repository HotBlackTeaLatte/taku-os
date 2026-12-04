package org.agentos.lab;

import java.util.concurrent.TimeUnit;

/**
 * Execution budget for one task turn. It stops counting while the turn, or one of its sub-agents,
 * waits for the user to answer a card; each card's own 30-minute limit is kept by the broker's
 * pending record (see QuestionClock). Streaming, tool calls and answers never renew the budget.
 * Pure: the caller passes the monotonic clock.
 */
final class TaskBudget {
    static final long EXECUTION_LIMIT_NANOS = TimeUnit.MINUTES.toNanos(15);

    enum Outcome { RUNNING, EXECUTION_EXPIRED }

    private final long executionLimit;
    private long executed, countedSince;
    private boolean waiting;

    TaskBudget(long now) { this(now, EXECUTION_LIMIT_NANOS); }

    TaskBudget(long now, long executionLimit) {
        this.executionLimit = executionLimit;
        countedSince = now;
    }

    /** Records whether the turn is waiting for the user at [now], then reports the budget state. */
    Outcome observe(long now, boolean waitingForUser) {
        if (waitingForUser && !waiting) {
            executed += now - countedSince;
            waiting = true;
        } else if (!waitingForUser && waiting) {
            waiting = false;
            countedSince = now;
        }
        return !waiting && executed + (now - countedSince) > executionLimit ? Outcome.EXECUTION_EXPIRED : Outcome.RUNNING;
    }

    boolean waiting() { return waiting; }

    /** Execution time left at [now], excluding time spent waiting for answers. */
    long executionLeftNanos(long now) {
        long used = executed + (waiting ? 0 : now - countedSince);
        return Math.max(0, executionLimit - used);
    }
}
