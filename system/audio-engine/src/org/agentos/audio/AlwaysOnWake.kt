// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager

/** Only a deliberate, unlocked enable arms the current service lifetime. No boot receiver. */
internal object AlwaysOnWake {
    const val START = "org.agentos.audio.WAKE_START"
    const val STOP = "org.agentos.audio.WAKE_STOP"
    const val PAUSE = "org.agentos.audio.WAKE_PAUSE"
    const val RESUME = "org.agentos.audio.WAKE_RESUME"
    @Volatile var state = "off"
    fun locked(context: Context) = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
        !context.getSystemService(PowerManager::class.java).isInteractive
    fun visible(context: Context): Boolean =
        context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)==android.content.pm.PackageManager.PERMISSION_GRANTED &&
            context.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()
    fun pauseResume(context: Context, pause: Boolean) {
        context.startService(Intent(context,AudioEngineService::class.java).setAction(if(pause) PAUSE else RESUME))
    }
    fun control(context: Context, enabled: Boolean) {
        if(enabled) {
            if(locked(context)) throw AudioFailure("DEVICE_LOCKED", "Unlock before enabling microphone listening")
            if(!visible(context)) throw AudioFailure("PERMISSION_DENIED", "Allow microphone and notifications before enabling wake word")
        }
        val intent=Intent(context,AudioEngineService::class.java).setAction(if(enabled) START else STOP).putExtra("preferenceSaved",true)
        if(enabled) context.startForegroundService(intent) else if(state!="off") context.startService(intent)
    }
}
