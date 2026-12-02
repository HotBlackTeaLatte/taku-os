package org.agentos.lab;

import android.os.Process;

import org.json.JSONObject;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** Device-local worker. UI never receives or reads the Codex login cache. */
public final class TaskBroker {
    static FileOutputStream guard;
    static java.nio.channels.FileLock guardLock;
    static final File ROOT = new File("/data/user/0/org.agentos.assistant/files/runtime"),
            TASKS = new File(ROOT, "tasks");

    static void retirePanelCapabilities() {
        File markers = new File(ROOT, "panel-tools");
        if (!markers.isDirectory()) return;
        try { SkillUninstall.deleteTree(markers.toPath()); }
        catch (Exception interrupted) { System.err.println("Retired Panel capability cleanup failed: " + interrupted.getMessage()); }
    }

    static String read(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) {
                out.write(b, 0, n);
                if (out.size() > 2097152) throw new IOException("record too large");
            }
            return out.toString("UTF-8");
        }
    }

    static void write(File f, String t) throws Exception {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(t.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!tmp.renameTo(f)) throw new IOException("atomic write failed");
        f.setReadable(true, false);
    }

    static void state(File dir, JSONObject r, String s, String m) throws Exception {
        write(
                new File(dir, "state.json"),
                new JSONObject()
                        .put("id", r.getString("id"))
                        .put("state", s)
                        .put("prompt", r.getString("prompt"))
                        .put("message", m)
                        .put("updatedAt", System.currentTimeMillis())
                        .toString());
    }

    private interface Binding { void bind() throws IOException; }

    private static void bindEarly(String name, Binding binding) throws IOException {
        try { binding.bind(); }
        catch (IOException taken) { throw new IOException(name + " is held by another process; retrying on restart", taken); }
    }

    private static void waitForUnlock() throws InterruptedException {
        while (true) {
            try {
                if (command("/system/bin/am", "get-started-user-state", "0").contains("RUNNING_UNLOCKED")) return;
            } catch (Exception notReady) {
                // Activity manager not ready yet.
            }
            Thread.sleep(3000);
        }
    }

    static String command(String... a) throws Exception {
        if (CleanupWork.active())
            return BoundedCommand.run(new File("/data/local/agentos/cleanup-output"), CleanupWork.timeout(), a);
        java.lang.Process p = new ProcessBuilder(a).redirectErrorStream(true).start();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (InputStream in = p.getInputStream()) {
            byte[] x = new byte[4096];
            int n;
            while ((n = in.read(x)) > 0) b.write(x, 0, n);
        }
        int c = p.waitFor();
        if (c != 0) throw new IOException("command exit=" + c + ": " + b.toString("UTF-8"));
        return b.toString("UTF-8");
    }

    static void notifyUser(String id) {
        try {
            command(
                    "/system/bin/am",
                    "broadcast",
                    "-a",
                    "org.agentos.assistant.TASK_UPDATE",
                    "-n",
                    "org.agentos.assistant/.TaskNotificationReceiver",
                    "--es",
                    "task_id",
                    id);
        } catch (Exception e) {
            System.err.println("notification: " + e);
        }
    }

    static void recoverInterrupted() throws Exception {
        File[] directories = TASKS.listFiles();
        if (directories == null) return;
        for (File directory : directories) {
            if (!directory.isDirectory()
                    || !new File(directory, "ready").exists()
                    || new File(directory, "done").exists()) continue;
            try {
                JSONObject status = new JSONObject(read(new File(directory, "state.json")));
                if ("running".equals(status.optString("state"))) {
                    JSONObject request = new JSONObject(read(new File(directory, "request.json")));
                    state(directory, request, "failed", "The background service restarted without confirming this turn completed. Check any actions already taken before resubmitting.");
                    write(new File(directory, "done"), "failed");
                    notifyUser(request.getString("id"));
                }
            } catch (Exception invalidRecord) {
                quarantine(directory);
            }
        }
    }

    /** Preserve unreadable records in place; one interrupted write must not stop the queue. */
    static void quarantine(File directory) throws Exception {
        File status = new File(directory, "state.json");
        File preserved = new File(directory, "state.invalid.json");
        if (status.exists() && !preserved.exists() && !status.renameTo(preserved)) {
            throw new IOException("cannot preserve invalid state");
        }
        String message = "The local task record is damaged. It was preserved and this turn was stopped. Check the results before resubmitting.";
        write(
                new File(directory, "response.json"),
                new JSONObject().put("ok", false).put("message", message).toString());
        write(
                new File(directory, "state.json"),
                new JSONObject()
                        .put("id", directory.getName())
                        .put("state", "failed")
                        .put("prompt", "")
                        .put("message", message)
                        .toString());
        write(new File(directory, "done"), "invalid-record");
    }

    public static void main(String[] args) throws Exception {
        // Any app can bind an abstract socket name, and apps can run before the user unlocks. Take
        // the broker's names first, then wait for credential-encrypted storage.
        bindEarly("taku-agent-account", AccountBridge::bindEarly);
        bindEarly("taku-agent-native", NativeBridge::bindEarly);
        try { AudioConfigBridge.bindEarly(); } catch (IOException unavailable) { System.err.println("audio config socket unavailable: " + unavailable); }
        waitForUnlock();
        try { command("/system_ext/bin/taku-runtime-start", "broker-setup"); }
        catch (Exception setup) { System.err.println("broker setup failed: " + setup.getMessage()); }
        ROOT.mkdirs();
        TASKS.mkdirs();
        guard = new FileOutputStream(new File(ROOT, "broker.lock"));
        guardLock = guard.getChannel().tryLock();
        if (guardLock == null) return;
        command("/system/bin/chown", "system:system", ROOT.getParent());
        command("/system/bin/chown", "-R", "system:system", ROOT.getPath());
        command("/system/bin/restorecon", "-R", ROOT.getPath());
        write(new File(ROOT, "broker.pid"), Integer.toString(Process.myPid()));
        recoverInterrupted();
        retirePanelCapabilities();
        AccountBridge.start();
        NativeBridge.start();
        // Taku Credits is optional: its relay must never keep the native socket, Magpie sync or the
        // task loop from starting, and it re-registers only after Magpie's startup reconcile.
        TakuProxyRelay.configureRuntime(
                new TakuProxyRelay.ProviderStoreBridge() {
                    @Override
                    public void register(String relayToken) throws Exception {
                        if (!MagpieSettings.startupReady) throw new IOException("MAGPIE_NOT_READY");
                        TakuCreditsCatalog.registerProvider(
                                SystemAi.SETTINGS, MagpieSettings.FILE, MagpieSettings.SECRETS, relayToken);
                    }

                    @Override
                    public void unregister() throws Exception {
                        TakuCreditsCatalog.unregisterProvider(
                                SystemAi.SETTINGS, MagpieSettings.FILE, MagpieSettings.SECRETS);
                    }
                },
                () -> TakuCreditsCatalog.isPersisted(MagpieSettings.SECRETS));
        try {
            TakuProxyRelay.start();
        } catch (Exception e) {
            System.err.println("Taku Credits relay: " + e);
        }
        MagpieSettings.afterStartup = TakuProxyRelay::restorePersisted;
        MagpieSettings.start();
        for (; ; ) {
            File[] dirs = TASKS.listFiles();
            if (dirs != null) {
                Arrays.sort(dirs, Comparator.comparing(File::getName));
                for (File dir : dirs) {
                    if (!dir.isDirectory()
                            || !new File(dir, "ready").exists()
                            || new File(dir, "done").exists()) continue;
                    try {
                        run(dir);
                    } catch (Exception e) {
                        try {
                            JSONObject r = new JSONObject(read(new File(dir, "request.json")));
                            JSONObject diagnostic = new JSONObject().put("type", e.getClass().getName());
                            if (e.getStackTrace().length > 0)
                                diagnostic.put("site", e.getStackTrace()[0].toString());
                            String detail = e.getMessage() == null ? "" : e.getMessage();
                            if (detail.startsWith("Assistant connection") || detail.startsWith("command exit="))
                                diagnostic.put("operationError", detail.substring(0, Math.min(detail.length(), 400)));
                            write(new File(dir, "diagnostic.json"), diagnostic.toString());
                            state(dir, r, "failed", detail.startsWith("Assistant network connection failed") || detail.startsWith("The current model does not support images") || detail.startsWith("Cannot confirm the current model's image capability")
                                    ? detail : "Background execution failed. Check the results before retrying.");
                            CodexAppServer.writePanelCompletion(dir, r, "failed");
                            notifyUser(r.getString("id"));
                            write(new File(dir, "done"), "failed");
                        } catch (Exception invalidRecord) {
                            quarantine(dir);
                        }
                    }
                }
            }
            CodexAppServer.tick();
            Thread.sleep(150);
        }
    }

    static boolean handlingControls;

    static void controls() throws Exception {
        if (handlingControls) return;
        handlingControls = true;
        try {
            File[] directories = TASKS.listFiles();
            if (directories == null) return;
            for (File directory : directories) {
                if (!directory.isDirectory()
                        || !new File(directory, "ready").exists()
                        || new File(directory, "done").exists()) continue;
                JSONObject request;
                try {
                    request = new JSONObject(read(new File(directory, "request.json")));
                } catch (Exception invalidRecord) {
                    quarantine(directory);
                    continue;
                }
                if ("agent_control".equals(request.optString("kind")))
                    CodexAppServer.control(directory, request);
            }
        } finally {
            handlingControls = false;
        }
    }

    static void run(File dir) throws Exception {
        JSONObject r = new JSONObject(read(new File(dir, "request.json")));
        if ("agent_control".equals(r.optString("kind"))) {
            CodexAppServer.control(dir, r);
            return;
        }
        if (new File(dir, "cancel").exists()) {
            state(dir, r, "cancelled", "Cancelled before execution.");
            CodexAppServer.writePanelCompletion(dir, r, "cancelled");
            write(new File(dir, "done"), "cancelled");
            notifyUser(r.getString("id"));
            return;
        }
        state(dir, r, "running", "Preparing the independent execution screen…");
        notifyUser(r.getString("id"));
        Thread.sleep(700);
        File contextImage = new File(dir, "context.png");
        if (!r.has("conversationId")) {
            command("/system/bin/screencap", "-p", contextImage.getPath());
            r.put("screenshot", contextImage.getPath());
        }
        command("/system_ext/bin/phone-display", "start");
        String id = command("/system_ext/bin/phone-display", "id").trim();
        if (!id.matches("[1-9][0-9]*")) throw new IOException("invalid virtual display ID");
        write(new File(dir, "display.id"), id);
        String primary = command("/system/bin/dumpsys", "activity", "activities");
        write(new File(dir, "activity-before.txt"), primary);
        r.put("displayId",id);
        CodexAppServer.run(dir, r);
        notifyUser(r.getString("id"));
    }
}
