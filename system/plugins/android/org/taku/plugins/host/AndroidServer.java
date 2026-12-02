package org.taku.plugins.host;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import java.io.*;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class AndroidServer {
    private static final int REQUEST_TIMEOUT_MS = 5_000;

    static boolean isCallerAuthorized(int uid, java.util.function.IntPredicate permissionProvider) {
        if (uid == 0 || uid == 1000 || uid == 2000) return true;
        return uid >= 10000 && permissionProvider.test(uid);
    }

    /**
     * REA's root frida-server is safe only behind the ROM launcher's loopback firewall. After an
     * upgrade the registry still holds the older manifest that runs the pack's own `rea-mcp`, and
     * God Mode loads it before boot provisioning can switch REA off or replace the manifest; it
     * is never started that way.
     */
    static final Map<String,String> ROM_LAUNCHERS = Map.of("org.taku.rea", "/system_ext/bin/taku-rea-mcp");

    private static final long DENIAL_CACHE_MS = 5_000;
    private static final Map<Integer, Long> recentDenials = new ConcurrentHashMap<>();

    /** A denied app is answered from memory for a few seconds, so it can't spawn a check per connection. */
    private static boolean hasRootPermission(int uid) {
        Long deniedAt = recentDenials.get(uid);
        if (deniedAt != null && System.nanoTime() - deniedAt < TimeUnit.MILLISECONDS.toNanos(DENIAL_CACHE_MS)) return false;
        boolean allowed = queryRootPermission(uid);
        if (allowed) recentDenials.remove(uid);
        else recentDenials.put(uid, System.nanoTime());
        return allowed;
    }

    private static boolean queryRootPermission(int uid) {
        Process proc = null;
        try {
            String req = Json.write(Map.of("uid", uid, "scope", "taku.root"));
            proc = new ProcessBuilder(
                    "/system/bin/content",
                    "call",
                    "--user", "0",
                    "--uri", "content://org.agentos.assistant.permissions",
                    "--method", "check",
                    "--arg", req)
                    .redirectErrorStream(true)
                    .start();
            String output = permissionOutput(proc);
            if (output == null) return false;
            int start = output.indexOf("result="), end = output.lastIndexOf("}]");
            if (start < 0 || end <= start) return false;
            Object parsed = Json.parse(output.substring(start + 7, end).trim());
            if (!(parsed instanceof Map)) return false;
            Map<?, ?> map = (Map<?, ?>) parsed;
            return Boolean.TRUE.equals(map.get("ok")) && Boolean.TRUE.equals(map.get("allowed"));
        } catch (Exception failClosed) {
            return false;
        } finally {
            if (proc != null) proc.destroyForcibly();
        }
    }

    static String permissionOutput(Process proc) throws IOException, InterruptedException {
        // Waiting after a blocking read does not impose a deadline. Permission responses
        // are small; a process that stalls (including on a full output pipe) fails closed.
        if (!proc.waitFor(5, TimeUnit.SECONDS) || proc.exitValue() != 0) return null;
        try (InputStream in = proc.getInputStream()) {
            byte[] bytes = in.readNBytes(65537);
            return bytes.length > 65536 ? null : new String(bytes, StandardCharsets.UTF_8);
        }
    }

    static <T> T readyManager(CompletableFuture<T> manager) throws PluginException {
        T loaded = manager.getNow(null);
        if (loaded == null) throw new PluginException("STARTING", "God Mode is still loading plugins");
        return loaded;
    }

    private static String readRequest(LocalSocket socket) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REQUEST_TIMEOUT_MS);
        InputStream timed = new FilterInputStream(socket.getInputStream()) {
            @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new SocketTimeoutException("God Mode request timed out");
                socket.setSoTimeout((int)Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
                return in.read(buffer, offset, length);
            }
        };
        return BoundedLine.read(new BufferedInputStream(timed), 1024 * 1024);
    }

    private static ExecutorService pool(String name, int threads, int queue) {
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(queue), task -> {
            Thread thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    public static void main(String[] args) throws Exception {
        String root = args.length > 0 ? args[0] : "/data/local/agentos/godmode";
        String socketName = args.length > 1 ? args[1] : "taku-godmode";
        // Bind before loading plugins: starting providers can take tens of seconds, and any app
        // could otherwise take the abstract name in that window. Requests report STARTING
        // during loading rather than occupying workers until the client has timed out.
        try (LocalServerSocket server = new LocalServerSocket(socketName)) {
            CompletableFuture<PluginManager> manager = new CompletableFuture<>();
            Thread loader = new Thread(() -> {
                try { manager.complete(new PluginManager(Paths.get(root), new AndroidPluginLoader(), ROM_LAUNCHERS)); }
                catch (Throwable error) {
                    System.err.println("God Mode failed to load: " + error);
                    System.exit(1);
                }
            }, "godmode-load");
            loader.setDaemon(true);
            loader.start();
            // Root, system and shell have their own workers, so apps can't crowd them out.
            ExecutorService trusted = pool("godmode-trusted", 4, 32);
            ExecutorService apps = pool("godmode-app", 2, 8);
            Object execution = new Object();
            while (true) {
                LocalSocket socket = server.accept();
                int peerUid;
                try { peerUid = socket.getPeerCredentials().getUid(); }
                catch (IOException unreadable) { close(socket); continue; }
                boolean privileged = peerUid == 0 || peerUid == 1000 || peerUid == 2000;
                try { (privileged ? trusted : apps).execute(() -> serve(socket, peerUid, manager, execution)); }
                catch (RejectedExecutionException busy) { close(socket); }
            }
        }
    }

    private static void close(LocalSocket socket) {
        try { socket.close(); } catch (IOException ignored) { }
    }

    private static void serve(LocalSocket socket, int peerUid, CompletableFuture<PluginManager> manager, Object execution) {
        try (LocalSocket ignored = socket) {
            socket.setSoTimeout(REQUEST_TIMEOUT_MS);
            BufferedWriter output = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            if (!isCallerAuthorized(peerUid, AndroidServer::hasRootPermission)) {
                Map<String, Object> denied = Map.of(
                        "ok", false,
                        "error", Map.of("code", "PERMISSION_DENIED", "message", "Root plugin access denied"));
                output.write(Json.write(denied));
                output.newLine();
                output.flush();
                return;
            }
            Map<String,Object> response;
            try {
                String line = readRequest(socket);
                if (line == null) throw new PluginException("USAGE", "invalid request");
                Object request = Json.parse(line);
                if (!(request instanceof Map)) throw new PluginException("USAGE", "request must be object");
                if ("shutdown".equals(((Map<?,?>)request).get("operation"))) throw new PluginException("USAGE", "use init to stop service");
                PluginManager loaded = readyManager(manager);
                // Requests run one at a time, as with the previous single-threaded loop.
                synchronized (execution) { response = Protocol.execute(loaded, (Map<?,?>)request); }
            } catch (Exception error) {
                String code = error instanceof PluginException ? ((PluginException)error).code : "INTERNAL";
                response = Map.of("ok", false, "error", Map.of("code", code, "message", String.valueOf(error.getMessage())));
            }
            output.write(Json.write(response)); output.newLine(); output.flush();
        } catch (IOException error) { System.err.println("God Mode connection failed: " + error); }
    }
}
