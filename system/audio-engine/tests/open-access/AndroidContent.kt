// SPDX-License-Identifier: Apache-2.0
package android.content

import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

open class Context {
    open val applicationContext: Context get() = this
    open val packageManager: PackageManager = PackageManager()
    open val contentResolver: ContentResolver = ContentResolver()
}
/** Answers content://org.agentos.assistant.permissions `check` with [allowed]; records each query. */
class ContentResolver {
    var allowed = false
    val checks = ArrayList<String>()
    fun call(uri: Uri, method: String, arg: String?, extras: Bundle?): Bundle? {
        checks.add("$uri $method $arg")
        if (uri.value != "content://org.agentos.assistant.permissions" || method != "check") return null
        return Bundle().apply { putString("result", org.json.JSONObject().put("ok", true).put("allowed", allowed).toString()) }
    }
}
class ContentValues
abstract class ContentProvider {
    var context: Context? = null
    abstract fun onCreate(): Boolean
    open fun call(method: String, arg: String?, extras: Bundle?): Bundle? = null
    abstract fun getType(uri: Uri): String?
    abstract fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor?
    abstract fun insert(uri: Uri, values: ContentValues?): Uri?
    abstract fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int
    abstract fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int
}
