package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Tells the assistant app when the set of unanswered ask_user / confirm_action cards changes, so
 * it can post or withdraw the lock-screen question notification. The app reads the questions
 * itself; the broadcast carries no content. Every way a card ends (answer, reject, turn end,
 * interrupt, runtime restart) shows up as a changed set, so no single removal path is special.
 *
 * The app's receipt names the keys it actually reconciled, read after this broadcast, and only
 * that set counts as notified: a later change, or one made while the broadcast was in flight, is
 * sent again. A failed broadcast or read leaves the app's state unknown, so it is sent again
 * after a backoff (1 s doubling to 60 s) whatever the cards are by then.
 */
final class PhoneQuestionNotices {
    private static final ExecutorService SENDER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "phone-question-notices");
        thread.setDaemon(true);
        return thread;
    });
    static final long FIRST_RETRY_MS = 1_000, MAX_RETRY_MS = 60_000;
    /** The keys the app reconciled its notifications to, or null when that is not confirmed. */
    static Supplier<Set<String>> send = PhoneQuestionNotices::broadcast;
    static Consumer<Runnable> executor = SENDER::execute;
    static LongSupplier clock = () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime());

    /** What the app last confirmed showing; null when unknown (startup, or after a failed send). */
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
            Set<String> shown;
            try { shown = send.get(); } catch (RuntimeException failed) { shown = null; }
            synchronized (PhoneQuestionNotices.class) {
                sending = false;
                delivered = shown;
                if (shown != null) {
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

    private static final java.util.regex.Pattern RECEIPT =
            java.util.regex.Pattern.compile("result=-1, data=\"keys:([0-9a-f,-]*)\"");

    /**
     * `am broadcast` waits for the receiver. After a successful reconcile it sets RESULT_OK (-1)
     * and the data `keys:<comma-separated keys it now shows>`.
     */
    private static Set<String> broadcast() {
        try {
            return receipt(TaskBroker.command("/system/bin/am", "broadcast", "-a", "org.agentos.assistant.QUESTIONS_CHANGED",
                    "-n", "org.agentos.assistant/.TaskNotificationReceiver"));
        } catch (Exception e) {
            System.err.println("question notification: " + e);
            return null;
        }
    }

    /** The keys in an `am broadcast` receipt, or null when the app did not confirm a reconcile. */
    static Set<String> receipt(String output) {
        java.util.regex.Matcher match = RECEIPT.matcher(output);
        if (!match.find()) return null;
        Set<String> keys = new TreeSet<>();
        for (String key : match.group(1).split(",")) if (!key.isEmpty()) keys.add(key);
        return keys;
    }
}
