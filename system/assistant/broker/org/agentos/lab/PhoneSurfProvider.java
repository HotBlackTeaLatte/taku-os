package org.agentos.lab;

import android.app.ActivityManager;
import android.content.AttributionSource;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONObject;

/** Root app_process transport. JSON uses stdin so escaped 32 KiB scripts never enter argv. */
public final class PhoneSurfProvider {
    private static final String MARKER = "TAKU_SURF_RESULT:";
    private static final int WIRE_BYTES = 2 * 1024 * 1024;
    private static final int REQUEST_CHARACTERS = 384 * 1024;
    interface Guard { void check() throws Exception; }

    static JSONObject call(int user, String authority, String method, JSONObject args, Guard guard) throws Exception {
        String unavailable = authority.equals(PhoneSurf.HOME) ? "HOME_UNAVAILABLE" : "SURF_UNAVAILABLE";
        String payload = args.toString();
        if (payload.length() > REQUEST_CHARACTERS) throw new IOException("INVALID_ARGUMENT");
        guard.check();
        ProcessBuilder builder = new ProcessBuilder("/system/bin/app_process", "/system/bin",
                PhoneSurfProvider.class.getName(), Integer.toString(user), authority, method);
        builder.environment().put("CLASSPATH", System.getProperty("java.class.path"));
        Process process;
        try { process = builder.redirectErrorStream(true).start(); }
        catch (IOException startFailed) { throw new IOException(unavailable); }
        FutureTask<String> output = new FutureTask<>(() -> {
            try (InputStream input = process.getInputStream()) {
                return new String(readBounded(input, WIRE_BYTES), StandardCharsets.UTF_8);
            }
        });
        Thread reader = new Thread(output, "surf-provider-result");
        reader.setDaemon(true);
        reader.start();
        FutureTask<Void> sending = new FutureTask<>(() -> {
            try (OutputStream input = process.getOutputStream()) {
                guard.check();
                input.write(payload.getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });
        Thread writer = new Thread(sending, "surf-provider-request");
        writer.setDaemon(true);
        writer.start();
        try {
            if (!process.waitFor(20, TimeUnit.SECONDS)) throw new IOException("TIMEOUT");
            sending.get(1, TimeUnit.SECONDS);
            String text = output.get(1, TimeUnit.SECONDS).trim();
            if (process.exitValue() != 0) throw new IOException(unavailable);
            int at = text.indexOf(MARKER);
            if (at < 0) throw new IOException(unavailable);
            JSONObject envelope;
            try { envelope = new JSONObject(text.substring(at + MARKER.length())); }
            catch (Exception malformed) { throw new IOException(unavailable); }
            if (!(envelope.opt("ok") instanceof Boolean)) throw new IOException(unavailable);
            if (envelope.getBoolean("ok")) {
                if (!envelope.has("result")) throw new IOException(unavailable);
            } else if (!(envelope.opt("code") instanceof String) || !(envelope.opt("message") instanceof String))
                throw new IOException(unavailable);
            return envelope;
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IOException(unavailable);
        } catch (TimeoutException timeout) { throw new IOException("TIMEOUT"); }
        finally {
            if (process.isAlive()) process.destroyForcibly();
            sending.cancel(true);
            output.cancel(true);
        }
    }

    private static byte[] readBounded(InputStream input, int max) throws Exception {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (result.size() + count > max) throw new IOException("RESULT_TOO_LARGE");
            result.write(buffer, 0, count);
        }
        return result.toByteArray();
    }

    public static void main(String[] args) {
        try {
            if (android.os.Process.myUid() != 0 || args.length != 3 || !args[0].matches("[0-9]{1,6}"))
                throw new IOException("PERMISSION_DENIED");
            String authority = args[1], method = args[2];
            if (!(authority.equals(PhoneSurf.AUTHORITY) || authority.equals(PhoneSurf.HOME)))
                throw new IOException("PERMISSION_DENIED");
            boolean allowed = authority.equals(PhoneSurf.AUTHORITY) && (method.equals("agent/execute") || method.equals("agent/revoke"));
            for (PhoneSurf.Action action : PhoneSurf.Action.values())
                if (!action.scoped && action.home() == authority.equals(PhoneSurf.HOME) && action.method.equals(method)) allowed = true;
            if (!allowed) throw new IOException("PERMISSION_DENIED");
            String payload = new String(readBounded(System.in, WIRE_BYTES), StandardCharsets.UTF_8);
            if (payload.length() > REQUEST_CHARACTERS) throw new IOException("INVALID_ARGUMENT");
            new JSONObject(payload);
            Bundle reply = callAsRoot(Integer.parseInt(args[0]), Uri.parse(authority).getAuthority(), method, payload);
            if (reply == null || reply.getString("result") == null) throw new IOException("SURF_UNAVAILABLE");
            String result = reply.getString("result");
            if (result.getBytes(StandardCharsets.UTF_8).length > WIRE_BYTES - MARKER.length())
                throw new IOException("RESULT_TOO_LARGE");
            System.out.println(MARKER + result);
            System.exit(0);
        } catch (Exception failure) {
            // Never print provider diagnostics, URLs, expressions, or page data to system logs.
            System.exit(1);
        }
    }

    private static Bundle callAsRoot(int user, String authority, String method, String payload) throws Exception {
        // Match Android's `content call` Binder identity and user selection.
        Class<?> managerType = Class.forName("android.app.IActivityManager");
        Object manager = ActivityManager.class.getMethod("getService").invoke(null);
        IBinder token = new Binder();
        Object holder = managerType.getMethod("getContentProviderExternal",
                String.class, int.class, IBinder.class, String.class)
                .invoke(manager, authority, user, token, "taku-surf");
        if (holder == null) throw new IOException("SURF_UNAVAILABLE");
        try {
            Object provider = holder.getClass().getField("provider").get(holder);
            AttributionSource caller = new AttributionSource.Builder(android.os.Process.myUid())
                    .setPackageName("root").build();
            return (Bundle) Class.forName("android.content.IContentProvider").getMethod("call",
                    AttributionSource.class, String.class, String.class, String.class, Bundle.class)
                    .invoke(provider, caller, authority, method, payload, null);
        } finally {
            managerType.getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                    .invoke(manager, authority, token, user);
        }
    }
}
