package org.agentos.lab;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Tells the assistant app when the set of unanswered ask_user / confirm_action cards changes, so
 * it can post or withdraw the lock-screen question notification. The app reads the questions
 * itself; the broadcast carries no content. Every way a card ends (answer, reject, turn end,
 * interrupt, runtime restart) shows up as a changed set, so no single removal path is special.
 */
final class PhoneQuestionNotices {
    private static final ExecutorService SENDER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "phone-question-notices");
        thread.setDaemon(true);
        return thread;
    });
    private static final AtomicBoolean queued = new AtomicBoolean();
    /** Null until the first check, so a broker restart always clears notices left by the old one. */
    private static Set<String> last;
    static Runnable send = PhoneQuestionNotices::broadcast;
    static java.util.function.Consumer<Runnable> executor = SENDER::execute;

    private PhoneQuestionNotices() {}

    static void check() {
        Set<String> keys;
        try {
            keys = keys(NativeBridge.pendingPhoneQuestions());
        } catch (Exception unavailable) {
            return;
        }
        if (keys.equals(last)) return;
        last = keys;
        // The app re-reads the full list, so one queued broadcast covers any number of changes.
        if (!queued.compareAndSet(false, true)) return;
        executor.accept(() -> {
            queued.set(false);
            send.run();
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

    static void reset() { last = null; queued.set(false); }

    private static void broadcast() {
        try {
            TaskBroker.command("/system/bin/am", "broadcast", "-a", "org.agentos.assistant.QUESTIONS_CHANGED",
                    "-n", "org.agentos.assistant/.TaskNotificationReceiver");
        } catch (Exception e) {
            System.err.println("question notification: " + e);
        }
    }
}
