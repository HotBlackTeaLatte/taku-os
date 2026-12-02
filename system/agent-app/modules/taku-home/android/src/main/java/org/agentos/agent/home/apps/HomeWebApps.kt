package org.agentos.agent.home.apps

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import org.agentos.agent.home.feed.FeedException
import org.json.JSONObject

internal object HomeWebApps {
  private const val SURF_PACKAGE = "org.taku.surf"
  private val surfUri = Uri.parse("content://org.taku.surf.open-access")
  private const val MAX_ICON_BYTES = 96 * 1024
  private const val MAX_ICON_BASE64 = MAX_ICON_BYTES * 4 / 3
  private const val MAX_ICON_EDGE = 256

  fun isSurfCaller(context: Context, callingPackage: String?, uid: Int): Boolean {
    if (callingPackage != SURF_PACKAGE) return false
    val pm = context.packageManager
    return try {
      pm.getPackageUid(SURF_PACKAGE, 0) == uid &&
        pm.checkSignatures(context.packageName, SURF_PACKAGE) == PackageManager.SIGNATURE_MATCH
    } catch (_: PackageManager.NameNotFoundException) {
      false
    }
  }

  fun id(args: JSONObject): String = (args.opt("webAppId") as? String)
    ?.takeIf { it.length in 1..128 && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-' } }
    ?: throw FeedException("INVALID_ARGUMENT", "webAppId must be 1–128 letters, digits, underscores or hyphens")

  fun slot(args: JSONObject): Slot.WebApp {
    val label = (args.opt("label") as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 512 }
      ?: throw FeedException("INVALID_ARGUMENT", "label must be 1–512 characters")
    val icon = (args.opt("icon") as? String)?.takeIf { it.length <= MAX_ICON_BASE64 }
    return Slot.WebApp(id(args), label, icon)
  }

  fun decodeIcon(icon: String): Bitmap? {
    if (icon.length > MAX_ICON_BASE64) return null
    return try {
      val bytes = Base64.decode(icon, Base64.DEFAULT)
      if (bytes.size > MAX_ICON_BYTES) return null
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
      if (bounds.outWidth !in 1..MAX_ICON_EDGE || bounds.outHeight !in 1..MAX_ICON_EDGE) return null
      BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (_: IllegalArgumentException) {
      null
    }
  }

  fun callSurf(context: Context, method: String, webAppId: String) {
    val raw = context.contentResolver.call(surfUri, method, JSONObject().put("webAppId", webAppId).toString(), null)
      ?.getString("result") ?: throw FeedException("SURF_UNAVAILABLE", "Surf provider is unavailable")
    val reply = JSONObject(raw)
    if (!reply.optBoolean("ok")) throw FeedException(reply.optString("code", "SURF_FAILED"), reply.optString("message"))
  }
}
