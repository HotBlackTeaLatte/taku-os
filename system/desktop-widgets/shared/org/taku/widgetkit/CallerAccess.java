package org.taku.widgetkit;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import org.json.JSONObject;

/**
 * Caller check for the widgets' exported data providers. Root, system, ADB shell, this app and
 * platform-signed components pass directly; any other app needs an App Permission Center
 * `taku.control` grant (default deny). Call it with `Binder.getCallingUid()` before clearing the
 * calling identity.
 */
public final class CallerAccess {
    private static final Uri GATE = Uri.parse("content://org.agentos.assistant.permissions");

    private CallerAccess() {}

    public static boolean allowed(Context context, int uid) {
        if (uid == 0 || uid == Process.SYSTEM_UID || uid == Process.SHELL_UID || uid == Process.myUid()) return true;
        PackageManager pm = context.getPackageManager();
        String[] packages = pm.getPackagesForUid(uid);
        if (packages == null || packages.length == 0) return false;
        for (String pkg : packages) {
            if (pm.checkSignatures("android", pkg) == PackageManager.SIGNATURE_MATCH) return true;
        }
        try {
            Bundle reply = context.getContentResolver().call(GATE, "check",
                    new JSONObject().put("uid", uid).put("scope", "taku.control").toString(), null);
            String raw = reply == null ? null : reply.getString("result");
            if (raw == null) return false;
            JSONObject verdict = new JSONObject(raw);
            return verdict.optBoolean("ok", false) && verdict.optBoolean("allowed", false);
        } catch (Exception failClosed) {
            return false;
        }
    }

    public static String denied() {
        return "{\"ok\":false,\"code\":\"PERMISSION_DENIED\",\"error\":\"PERMISSION_DENIED: widget data requires App Permission Center taku.control\"}";
    }
}
