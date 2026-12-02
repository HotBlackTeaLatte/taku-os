package org.taku.surf

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

private var webApps: SurfWebApps? = null

internal fun surfWebApps(context: Context): SurfWebApps =
    webApps ?: SurfWebApps(context.applicationContext).also { webApps = it }

class SurfReconcileReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        surfWebApps(context).afterReconcile { pending.finish() }
    }
}
