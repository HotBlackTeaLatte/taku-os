package org.agentos.assistant

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import java.io.IOException
import org.json.JSONObject

/**
 * The Taku AI page's Taku Credits card. Each action is the same [TakuAuthManager] call the
 * on-device Agent makes through `taku_account/` on open access; the password arrives as the
 * secret field's descriptor and never passes through JavaScript.
 */
internal object TakuAccountUi {
    val ACTIONS = setOf(
        "takuAccountRead", "takuAccountLogin", "takuAccountGoogle", "takuAccountCancel",
        "takuAccountRefresh", "takuAccountLogout", "takuAccountClearExpired",
    )

    @JvmStatic
    fun execute(context: Context, action: String, input: JSONObject, extras: Bundle?): JSONObject {
        TakuAccountTokenServer.ensureStarted(context)
        val manager = TakuAuthManager.get(context)
        return when (action) {
            "takuAccountRead" -> manager.status()
            "takuAccountLogin" -> {
                val password = AssistantAccounts.credentialText(extras) ?: throw IOException("KEY_SOURCE_REQUIRED")
                if (password.isEmpty()) throw IOException("SECRET_EMPTY")
                manager.loginWithPassword(input.getString("email"), password)
            }
            "takuAccountGoogle" -> {
                val started = manager.startGoogleOAuth(null)
                try {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(started.getString("authorizeUrl")))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } catch (_: ActivityNotFoundException) {
                    manager.cancelOAuth()
                    throw IOException("BROWSER_UNAVAILABLE")
                }
                manager.status()
            }
            "takuAccountCancel" -> { manager.cancelOAuth(); manager.status() }
            "takuAccountRefresh" -> manager.refreshAccount()
            "takuAccountLogout" -> manager.logout()
            "takuAccountClearExpired" -> { manager.clearExpired(); manager.status() }
            else -> throw IOException("UNSUPPORTED_ACTION")
        }
    }
}
