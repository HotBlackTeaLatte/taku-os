package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import org.json.JSONObject;
import org.json.JSONTokener;

/** Presents an existing exact lease through the same public entry point as the UI. */
final class BackgroundPresentation {
    private static final long LAUNCH_TIMEOUT_MS = 5_000;
    private static final int OWNER_USER = 0;
    interface CurrentUser { int read() throws Exception; }
    interface Launch { String run(String[] command) throws Exception; }

    private static final class UserRejected extends IOException {
        UserRejected(String code) { super(code); }
    }

    static int duration(JSONObject args) throws IOException {
        Object value = args.opt("durationSeconds");
        if (value == null) return 600;
        if (!(value instanceof Number number) || number.doubleValue() != number.intValue()
                || number.intValue() < 10 || number.intValue() > 1800)
            throw new IOException("INVALID_PRESENTATION_DURATION");
        return number.intValue();
    }

    static String[] previewCommand(String thread, String key, String generation, String allocationId,
            int userId) throws Exception {
        JSONObject lease = new JSONObject().put("threadId", thread).put("screenKey", key)
                .put("generation", generation).put("allocationId", allocationId);
        return new String[]{"/system/bin/content", "call", "--user", Integer.toString(userId), "--uri",
                "content://org.agentos.assistant.open-access", "--method", "workspaces/preview",
                "--arg", lease.toString()};
    }

    static void requireOpened(String output, String thread) throws Exception {
        int start = output.indexOf("{\"ok\":");
        if (start < 0) throw new IOException("BACKGROUND_VIEWER_LAUNCH_FAILED");
        Object decoded = new JSONTokener(output.substring(start)).nextValue();
        if (!(decoded instanceof JSONObject envelope) || !envelope.optBoolean("ok"))
            throw new IOException("BACKGROUND_VIEWER_LAUNCH_FAILED");
        JSONObject result = envelope.optJSONObject("result");
        if (result == null || !result.optBoolean("opened") || !thread.equals(result.optString("threadId")))
            throw new IOException("BACKGROUND_VIEWER_LAUNCH_FAILED");
    }

    static JSONObject show(DedicatedScreens registry, String thread,
            PhoneExecutionScreens.Screen screen, int seconds) throws Exception {
        return show(registry, thread, screen, seconds, PhoneExecutionScreens.DEVICE_HOST::currentUser,
                command -> BoundedCommand.run(new File(TaskBroker.ROOT, "viewer-output"), LAUNCH_TIMEOUT_MS, command));
    }

    static JSONObject show(DedicatedScreens registry, String thread,
            PhoneExecutionScreens.Screen screen, int seconds, CurrentUser currentUser, Launch launch) throws Exception {
        requireOwnerUser(screen, currentUser);
        JSONObject receipt = registry.present(thread, screen.screenKey, screen.generation, seconds);
        String allocationId = receipt.getString("allocationId");
        try {
            String[] command = previewCommand(thread, screen.screenKey, screen.generation, allocationId, screen.userId);
            requireOwnerUser(screen, currentUser);
            requireOpened(launch.run(command), thread);
            requireOwnerUser(screen, currentUser);
            return receipt.put("viewerLaunched", true).put("requiresObservation", true);
        } catch (Exception failure) {
            registry.cancelPresentation(thread, screen.screenKey, screen.generation, allocationId);
            if (failure instanceof UserRejected rejected) throw rejected;
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IOException("BACKGROUND_VIEWER_LAUNCH_FAILED", failure);
        }
    }

    private static void requireOwnerUser(PhoneExecutionScreens.Screen screen, CurrentUser currentUser) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        int activeUser = currentUser.read();
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (activeUser != screen.userId) throw new UserRejected("ANDROID_USER_CHANGED");
        // workspaces/preview uses the Assistant provider's owner-user gate.
        if (screen.userId != OWNER_USER) throw new UserRejected("BACKGROUND_VIEWER_OWNER_USER_REQUIRED");
    }
}
