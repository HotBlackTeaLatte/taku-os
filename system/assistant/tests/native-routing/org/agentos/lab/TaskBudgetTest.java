package org.agentos.lab;

import static org.agentos.lab.TaskBudget.Outcome.EXECUTION_EXPIRED;
import static org.agentos.lab.TaskBudget.Outcome.RUNNING;

import java.util.concurrent.TimeUnit;

/** Execution time pauses while a question waits; each wait has its own limit. */
public final class TaskBudgetTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private static long min(long minutes) { return TimeUnit.MINUTES.toNanos(minutes); }

    public static void main(String[] args) {
        long t0 = 1_000_000L;
        TaskBudget plain = new TaskBudget(t0);
        check(plain.observe(t0 + min(14), false) == RUNNING, "14 minutes of work is within budget");
        check(plain.observe(t0 + min(15) + 1, false) == EXECUTION_EXPIRED, "Work past 15 minutes expires");

        // 10 minutes of work, a 20-minute wait, 4 more minutes of work: 14 minutes counted.
        TaskBudget paused = new TaskBudget(t0);
        check(paused.observe(t0 + min(10), true) == RUNNING, "Asking at minute 10 is within budget");
        check(paused.waiting() && paused.executionLeftNanos(t0 + min(20)) == min(5), "Execution clock stops while waiting");
        check(paused.observe(t0 + min(29), true) == RUNNING, "Waiting never expires the execution budget");
        check(paused.observe(t0 + min(30), false) == RUNNING, "Answered: work resumes");
        check(paused.observe(t0 + min(34), false) == RUNNING, "14 counted minutes stay within budget");
        check(paused.observe(t0 + min(35) + 1, false) == EXECUTION_EXPIRED, "The budget still ends once 15 working minutes pass");

        // Waits never renew the budget: only the minute between two questions counts.
        TaskBudget twice = new TaskBudget(t0);
        twice.observe(t0, true);
        twice.observe(t0 + min(25), false);
        twice.observe(t0 + min(26), true);
        check(twice.executionLeftNanos(t0 + min(50)) == min(14), "Only the minute between questions was counted");
        check(twice.observe(t0 + min(90), true) == RUNNING, "A long wait is never a timeout; the card's own deadline ends it");
        System.out.println("TaskBudgetTest: " + checks + " checks passed");
    }
}
