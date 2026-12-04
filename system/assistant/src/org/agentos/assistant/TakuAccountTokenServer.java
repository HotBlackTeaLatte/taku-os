package org.agentos.assistant;

import android.content.Context;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.system.Os;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * UID-restricted local socket bridge exposing only short-lived access tokens to the root/system
 * Broker (TakuProxyRelay). Refresh tokens and Keystore ciphertext never leave org.agentos.assistant.
 * Uses a filesystem Unix socket under /data/local/agentos/runtime/sockets (0750 system:system)
 * so ordinary apps cannot pre-bind/squat the socket name before this service starts.
 */
final class TakuAccountTokenServer {
    static final String SOCKET_NAME = "taku-account-token";
    static final File SOCKET_DIR = new File("/data/local/agentos/runtime/sockets");
    static final File SOCKET_FILE = new File(SOCKET_DIR, SOCKET_NAME);
    private static final int MAX_REQUEST_BYTES = 4096;
    /** Longer than a refresh (10s connect + 15s read) so a slow refresh is answered, not dropped. */
    static final int CLIENT_TIMEOUT_MS = 40_000;
    private static volatile boolean started;
    private static FileOutputStream lockStream;
    private static FileLock socketLock;
    /** Retain the bound LocalSocket so GC does not close the FD wrapped by LocalServerSocket. */
    private static LocalSocket boundSocket;
    private static LocalServerSocket serverSocket;
    /**
     * One worker per connection: a refresh blocks only the requests that need its token, and the
     * other relay requests (and their single-flight waiters) are answered concurrently.
     */
    private static final ExecutorService WORKERS = new ThreadPoolExecutor(
            0, 16, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
                Thread thread = new Thread(r, "taku-account-token-worker");
                thread.setDaemon(true);
                return thread;
            });

    private TakuAccountTokenServer() {}

    static synchronized void ensureStarted(Context context) {
        if (started) return;
        final Context appContext = context.getApplicationContext();
        FileOutputStream guard = null;
        FileLock lock = null;
        LocalSocket raw = null;
        try {
            if (!SOCKET_DIR.exists()) SOCKET_DIR.mkdirs();
            if (!SOCKET_DIR.isDirectory()
                    || !SOCKET_DIR.getCanonicalPath().equals(SOCKET_DIR.getAbsolutePath())) {
                return;
            }
            guard = new FileOutputStream(new File(SOCKET_DIR, SOCKET_NAME + ".lock"));
            lock = guard.getChannel().tryLock();
            if (lock == null) {
                guard.close();
                return;
            }
            Path socketPath = SOCKET_FILE.toPath();
            if (Files.exists(socketPath, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isDirectory(socketPath, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Token socket path is a directory");
                }
                Files.delete(socketPath);
            }
            raw = new LocalSocket(LocalSocket.SOCKET_STREAM);
            raw.bind(new LocalSocketAddress(SOCKET_FILE.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            Os.chmod(SOCKET_FILE.getPath(), 0600);
            LocalServerSocket server = new LocalServerSocket(raw.getFileDescriptor());
            lockStream = guard;
            socketLock = lock;
            boundSocket = raw;
            serverSocket = server;
            started = true;
            Thread listener =
                    new Thread(
                            () -> {
                                while (true) {
                                    LocalSocket client;
                                    try {
                                        client = server.accept();
                                    } catch (IOException e) {
                                        continue;
                                    }
                                    try {
                                        WORKERS.execute(() -> serve(appContext, client));
                                    } catch (RuntimeException rejected) {
                                        closeQuietly(client);
                                    }
                                }
                            },
                            "taku-account-token-server");
            listener.setDaemon(true);
            listener.start();
        } catch (Exception ignored) {
            if (raw != null) closeQuietly(raw);
            if (lock != null) {
                try { lock.release(); } catch (IOException ignoredRelease) {}
            }
            if (guard != null) {
                try { guard.close(); } catch (IOException ignoredClose) {}
            }
            // Avoid failing service creation if another instance already bound the socket.
        }
    }

    private static void serve(Context appContext, LocalSocket socket) {
        try (LocalSocket client = socket) {
            int uid = client.getPeerCredentials().getUid();
            if (uid != 0 && uid != 1000) return;
            client.setSoTimeout(CLIENT_TIMEOUT_MS);
            JSONObject req = readJson(client.getInputStream());
            JSONObject resp = handleRequest(TakuAuthManager.get(appContext), req);
            client.getOutputStream().write(resp.toString().getBytes(StandardCharsets.UTF_8));
            client.getOutputStream().flush();
        } catch (Exception ignored) {
            // Never log token payloads or request credentials.
        }
    }

    private static void closeQuietly(LocalSocket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    static JSONObject handleRequest(TakuAuthManager manager, JSONObject req) {
        try {
            String action = req.optString("action", "getAccessToken");
            if (!"getAccessToken".equals(action)) {
                return new JSONObject().put("ok", false).put("code", "UNKNOWN_ACTION");
            }
            boolean forceRefresh = req.optBoolean("forceRefresh", false);
            String token = manager.getValidAccessToken(forceRefresh);
            return new JSONObject().put("ok", true).put("accessToken", token);
        } catch (Exception e) {
            String code = e.getMessage();
            if (code == null || !code.matches("ERR_[A-Z0-9_]{2,64}")) {
                code = "ERR_TOKEN_UNAVAILABLE";
            }
            try {
                return new JSONObject().put("ok", false).put("code", code);
            } catch (Exception impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }

    private static JSONObject readJson(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        int n;
        while ((n = in.read(buffer)) != -1) {
            out.write(buffer, 0, n);
            if (out.size() > MAX_REQUEST_BYTES) {
                throw new IOException("Request too large");
            }
        }
        String raw = out.toString(StandardCharsets.UTF_8).trim();
        return raw.isEmpty() ? new JSONObject() : new JSONObject(raw);
    }
}
