package org.taku.surf

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class SurfProvider : ContentProvider() {
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val context = requireNotNull(context)
        val uid = Binder.getCallingUid()
        return try {
            authorize(context, uid, method)
            if (!context.getSystemService(UserManager::class.java).isUserUnlocked) {
                surfFail("USER_LOCKED", "Unlock this Android user to access Surf")
            }
            if (extras != null && !extras.isEmpty) surfInvalid("Pass Surf arguments as JSON")
            val args = parseSurfArgs(arg)
            if (Looper.myLooper() == Looper.getMainLooper()) {
                surfFail("INTERNAL_ERROR", "Call Surf from a background thread")
            }
            val promise = CompletableFuture<Result<JSONObject>>()
            val token = Binder.clearCallingIdentity()
            try {
                main.post {
                    val reply: SurfReply = { promise.complete(it) }
                    deliver(reply) {
                        val browser = SurfBrowser.get(context)
                        val live = {
                            if (promise.isDone) surfFail("TIMEOUT", "The Surf call is no longer active")
                        }
                        when (method) {
                            "agent/execute" -> {
                                live()
                                args.fields("method", "args", "lease")
                                browser.call(args.string("method"), args.objectArg("args"),
                                    lease = SurfLease.parse(args.objectArg("lease")), live = live, reply = reply)
                            }
                            "agent/revoke" -> {
                                args.fields("allocationId", "controlRevision", "turnId")
                                if (args.has("controlRevision") && args.has("turnId")) {
                                    surfInvalid("Revoke a control revision or one turn")
                                }
                                browser.revoke(args.string("allocationId"), args.takeIf { it.has("controlRevision") }
                                    ?.natural("controlRevision"), args.takeIf { it.has("turnId") }?.string("turnId"))
                                reply.ok(JSONObject().put("status", "revoked"))
                            }
                            else -> browser.call(method, args, live = live, reply = reply)
                        }
                    }
                }
                try {
                    val result = promise.get(15, TimeUnit.SECONDS).getOrThrow()
                    response(JSONObject().put("ok", true).put("result", result))
                } catch (_: TimeoutException) {
                    promise.cancel(false)
                    surfFail("TIMEOUT", "Surf did not respond in time")
                } catch (_: InterruptedException) {
                    promise.cancel(false)
                    Thread.currentThread().interrupt()
                    surfFail("TIMEOUT", "Surf's response was interrupted")
                }
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        } catch (error: Exception) {
            val failure = error as? SurfError ?: SurfError("INTERNAL_ERROR", "Surf operation failed")
            response(JSONObject().put("ok", false).put("code", failure.code).put("message", failure.message))
        }
    }

    private fun authorize(context: Context, uid: Int, method: String) {
        if (method == "agent/execute" || method == "agent/revoke") {
            if (uid != Process.ROOT_UID) surfFail("PERMISSION_DENIED", "Broker identity required")
            return
        }
        if (uid == Process.ROOT_UID || uid == Process.SHELL_UID || uid == Process.SYSTEM_UID || uid == Process.myUid()) return
        if (UserHandle.getUserHandleForUid(uid) != Process.myUserHandle()) surfFail("PERMISSION_DENIED", "Android user mismatch")
        val pm = context.packageManager
        val pkg = callingPackage
        if (pkg == HOME_PACKAGE && (method == "webapps/open" || method == "webapps/remove")) {
            val homeUid = try {
                pm.getPackageUid(HOME_PACKAGE, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                -1
            }
            if (homeUid == uid && pm.checkSignatures(uid, Process.myUid()) == PackageManager.SIGNATURE_MATCH) return
        }
        if (pkg == ASSISTANT_PACKAGE && pm.checkSignatures(uid, Process.SYSTEM_UID) == PackageManager.SIGNATURE_MATCH) return
        // Any other app is governed by the App Permission Center (default deny), like every Taku
        // surface: reading what Surf offers needs taku.control; sessions, pages, scripts, settings
        // changes and web app changes act on the user's browsing and need taku.root.
        if (uid >= Process.FIRST_APPLICATION_UID && permissionCenterAllows(context, uid, scopeFor(method))) return
        surfFail("PERMISSION_DENIED", "Caller is not authorized for Surf")
    }

    private fun scopeFor(method: String): String = if (method in CONTROL_METHODS) "taku.control" else "taku.root"

    private fun permissionCenterAllows(context: Context, uid: Int, scope: String): Boolean = try {
        val raw = context.contentResolver.call(PERMISSION_CENTER, "check",
            JSONObject().put("uid", uid).put("scope", scope).toString(), null)?.getString("result")
        val verdict = raw?.let(::JSONObject)
        verdict != null && verdict.optBoolean("ok") && verdict.optBoolean("allowed")
    } catch (_: Exception) {
        false
    }

    private fun response(envelope: JSONObject): Bundle {
        val json = envelope.toString()
        val bounded = if (json.length <= MAX_WIRE_CHARS) json else JSONObject().put("ok", false)
            .put("code", "RESULT_TOO_LARGE").put("message", "Surf response is too large").toString()
        return Bundle().apply { putString("result", bounded) }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = unsupported()
    override fun getType(uri: Uri): String? = unsupported()
    override fun insert(uri: Uri, values: ContentValues?): Uri? = unsupported()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = unsupported()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = unsupported()

    private fun unsupported(): Nothing = throw UnsupportedOperationException("Use ContentProvider.call")

    companion object {
        private const val HOME_PACKAGE = "org.agentos.agent"
        private const val ASSISTANT_PACKAGE = "org.agentos.assistant"
        private val PERMISSION_CENTER = Uri.parse("content://org.agentos.assistant.permissions")
        /** Read-only methods that expose no browsing content. */
        private val CONTROL_METHODS = setOf("capabilities", "settings/read", "webapps/list")
        internal const val MAX_WIRE_CHARS = 384 * 1024
    }
}
