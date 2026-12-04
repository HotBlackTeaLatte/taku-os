package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Tells the assistant app when the set of unanswered ask_user / confirm_action cards changes, so
 * it can post or withdraw the lock-screen question notification. The app reads the questions
 * itself; the broadcast carries no content. Every way a card ends (answer, reject, turn end,
 * interrupt, runtime restart) shows up as a changed set, so no single removal path is special.
 *
 * A set counts as notified only once the app confirms it read the broker and reconciled. A failed
 * broadcast or read is retried with backoff (1 s doubling to 60 s) for as long as the set differs.
 */
final class PhoneQuestionNotices {
    private static final ExecutorService SENDER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "phone-question-notices");
        thread.setDaemon(true);
        return thread;
    });
    static final long FIRST_RETRY_MS = 1_000, MAX_RETRY_MS = 60_000;
    /** Returns true only when the app confirmed it reconciled its notifications. */
    static BooleanSupplier send = PhoneQuestionNotices::broadcast;
    static Consumer<Runnable> executor = SENDER::execute;
    static LongSupplier clock = () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime());

    /** Null until a delivery succeeds, so a broker restart always clears notices left by the old one. */
    private static Set<String> delivered;
    private static boolean sending;
    private static int failures;
    private static long retryAt;

    private PhoneQuestionNotices() {}

    static void check() {
        Set<String> keys;
        try {
            keys = keys(NativeBridge.pendingPhoneQuestions());
        } catch (Exception unavailable) {
            return;
        }
        synchronized (PhoneQuestionNotices.class) {
            if (sending || keys.equals(delivered) || clock.getAsLong() < retryAt) return;
            sending = true;
        }
        executor.accept(() -> {
            boolean ok;
            try { ok = send.getAsBoolean(); } catch (RuntimeException failed) { ok = false; }
            synchronized (PhoneQuestionNotices.class) {
                sending = false;
                if (ok) {
                    // The app read the list itself, after this snapshot; a later change triggers again.
                    delivered = keys;
                    failures = 0;
                    retryAt = 0;
                } else {
                    retryAt = clock.getAsLong() + Math.min(MAX_RETRY_MS, FIRST_RETRY_MS << Math.min(failures, 6));
                    failures++;
                }
            }
        });
    }

    static Set<String> keys(JSONObject pending) {
        Set<String> keys = new TreeSet<>();
        JSONArray requests = pending.optJSONArray("requests");
        if (requests != null) for (int i = 0; i < requests.length(); i++) {
            JSONObject request = requests.optJSONObject(i);
            if (request != null && !request.optString("key").isEmpty()) keys.add(request.optString("key"));
        }
        return keys;
    }

    static synchronized void reset() { delivered = null; sending = false; failures = 0; retryAt = 0; }

    /** `am broadcast` waits for the receiver; it sets RESULT_OK (-1) only after a successful reconcile. */
    private static boolean broadcast() {
        try {
            String out = TaskBroker.command("/system/bin/am", "broadcast", "-a", "org.agentos.assistant.QUESTIONS_CHANGED",
                    "-n", "org.agentos.assistant/.TaskNotificationReceiver");
            return out.contains("result=-1");
        } catch (Exception e) {
            System.err.println("question notification: " + e);
            return false;
        }
    }
}
