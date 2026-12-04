package org.agentos.lab;

import static org.agentos.lab.TaskBudget.Outcome.EXECUTION_EXPIRED;
import static org.agentos.lab.TaskBudget.Outcome.QUESTION_EXPIRED;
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
        check(paused.questionLeftNanos(t0 + min(20)) == min(20), "The question has its own 30-minute clock");
        check(paused.observe(t0 + min(29), true) == RUNNING, "A 19-minute wait is not a timeout");
        check(paused.observe(t0 + min(30), false) == RUNNING, "Answered: work resumes");
        check(paused.observe(t0 + min(34), false) == RUNNING, "14 counted minutes stay within budget");
        check(paused.observe(t0 + min(35) + 1, false) == EXECUTION_EXPIRED, "The budget still ends once 15 working minutes pass");

        TaskBudget unanswered = new TaskBudget(t0);
        unanswered.observe(t0 + min(1), true);
        check(unanswered.observe(t0 + min(31), true) == RUNNING, "Exactly 30 minutes of waiting is still allowed");
        check(unanswered.observe(t0 + min(31) + 1, true) == QUESTION_EXPIRED, "An unanswered question expires after 30 minutes");

        // Each question gets a fresh 30 minutes; waits never renew the execution budget.
        TaskBudget twice = new TaskBudget(t0);
        twice.observe(t0, true);
        twice.observe(t0 + min(25), false);
        twice.observe(t0 + min(26), true);
        check(twice.observe(t0 + min(50), true) == RUNNING, "A second question starts its own 30 minutes");
        check(twice.executionLeftNanos(t0 + min(50)) == min(14), "Only the minute between questions was counted");
        check(twice.questionLeftNanos(t0 + min(50)) == min(6), "Second question has 6 minutes left");
        check(new TaskBudget(t0).questionLeftNanos(t0) == -1, "No question, no question clock");
        System.out.println("TaskBudgetTest: " + checks + " checks passed");
    }
}
