package org.agentos.assistant

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

/** Restore durable owners after unlock/reboot/time changes. */
class MatterReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        Thread({
            try {
                // Taku Credits is optional: its failure never skips the Matter recovery below.
                try {
                    val unlockManager = context.getSystemService(android.os.UserManager::class.java)
                    if (unlockManager == null || unlockManager.isUserUnlocked) {
                        TakuAccountTokenServer.ensureStarted(context)
                        TakuAuthManager.get(context).onUserUnlocked()
                    }
                } catch (_: Exception) {
                    // The account stays locked_boot and is loaded again on its next request.
                }
                val runtime = MatterRuntime.get(context)
                runtime.migrateCards()
                runtime.recoverPanelUpdates()
                runtime.recover()
                DiningPollBooking.restore(context)
            } catch (_: Exception) {
            } finally {
                if (!Handler(Looper.getMainLooper()).post {
                    try { BackgroundScreenTasks.restore(context) }
                    finally { pending.finish() }
                }) pending.finish()
            }
        }, "matter-recovery").start()
    }
}
