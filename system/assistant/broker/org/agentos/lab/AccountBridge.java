package org.agentos.lab;

import android.net.LocalServerSocket;
import android.net.LocalSocket;

import java.nio.charset.StandardCharsets;

/** Read-only RAM snapshot endpoint. No task queue, model calls, or credential file access. */
final class AccountBridge {
    private static LocalServerSocket early;

    /** Takes the socket name before the user unlocks, so an app can't hold it first (see TaskBroker). */
    static synchronized void bindEarly() throws java.io.IOException {
        if (early == null) early = new LocalServerSocket("taku-agent-account");
    }

    static void start() throws Exception {
        LocalServerSocket server;
        synchronized (AccountBridge.class) {
            server = early != null ? early : new LocalServerSocket("taku-agent-account");
            early = null;
        }
        Thread reader =
                new Thread(
                        () -> {
                            for (; ; ) {
                                try (LocalSocket client = server.accept()) {
                                    int uid = client.getPeerCredentials().getUid();
                                    if (uid != 0 && uid != 1000) continue;
                                    client.setSoTimeout(2000);
                                    client.getOutputStream()
                                            .write(
                                                    AgentAccount.snapshot()
                                                            .getBytes(StandardCharsets.UTF_8));
                                } catch (Exception ignored) {
                                    // Do not log account payloads, one-time codes, or authorization
                                    // URLs.
                                }
                            }
                        },
                        "taku-account-view");
        reader.setDaemon(true);
        reader.start();
    }
}
