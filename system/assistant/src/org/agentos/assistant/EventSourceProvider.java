package org.agentos.assistant;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import java.util.Iterator;
import org.json.JSONObject;

/**
 * Ingress for first-party proactive event producers in other Taku APKs (Memory's notification tap and
 * nudges, Location Arrival, Proactivity). The producer identity is the calling package, taken from
 * Binder and accepted only when it is signed with the platform key, exactly like this app; the event
 * bus then checks that this package may publish the requested source. A request body can never name
 * its own producer.
 *
 * <p>{@code call("publish", {"source": ..., "fields": {...}})} returns {@code {ok:true,result}} or
 * {@code {ok:false,code}}. Fields are clipped and keyed by the task service, not here.
 */
public final class EventSourceProvider extends ContentProvider {
    public static final String AUTHORITY = "org.agentos.assistant.event-sources";
    private static final int MAX_REQUEST = 32_000;

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        out.putString("result", answer(method, arg).toString());
        return out;
    }

    private JSONObject answer(String method, String arg) {
        try {
            if (!"publish".equals(method) || arg == null || arg.isEmpty() || arg.length() > MAX_REQUEST) return error("INVALID_ARGUMENT");
            JSONObject input = new JSONObject(arg);
            for (Iterator<String> it = input.keys(); it.hasNext(); ) {
                String key = it.next();
                if (!key.equals("source") && !key.equals("fields")) return error("UNSUPPORTED_PARAMETER");
            }
            Context context = getContext();
            if (context == null) return error("SOURCE_UNAVAILABLE");
            String producer = producer(context, Binder.getCallingUid());
            if (producer == null) return error("PERMISSION_DENIED");
            long identity = Binder.clearCallingIdentity();
            try {
                JSONObject result = NativeClient.exchange(new JSONObject().put("op", "proactiveEventSource").put("producer", producer)
                        .put("source", input.optString("source")).put("fields", input.optJSONObject("fields")), 10_000);
                return new JSONObject().put("ok", true).put("result", result);
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        } catch (NativeClient.Failure failure) {
            return error(failure.getCode());
        } catch (Exception failure) {
            String message = failure.getMessage();
            return error(message != null && message.matches("[A-Z][A-Z0-9_]{2,63}") ? message : "SOURCE_UNAVAILABLE");
        }
    }

    /**
     * The one platform-signed package behind {@code uid}, or null. A shared UID with several packages is
     * ambiguous and refused; this app itself (system UID) publishes in process instead.
     */
    static String producer(Context context, int uid) {
        PackageManager pm = context.getPackageManager();
        String[] packages = pm.getPackagesForUid(uid);
        if (packages == null || packages.length != 1) return null;
        return pm.checkSignatures(packages[0], context.getPackageName()) == PackageManager.SIGNATURE_MATCH ? packages[0] : null;
    }

    static JSONObject error(String code) {
        try { return new JSONObject().put("ok", false).put("code", code); }
        catch (Exception impossible) { return new JSONObject(); }
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) { throw new UnsupportedOperationException(); }
    @Override public String getType(Uri uri) { return "application/vnd.taku.event-source+json"; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
