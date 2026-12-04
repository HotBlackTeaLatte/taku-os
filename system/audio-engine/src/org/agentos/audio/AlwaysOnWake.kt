// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager

/**
 * Only a deliberate, unlocked enable arms wake listening. The arm survives the engine process within
 * one boot ([EarStore], restored by the service); a reboot needs a new enable ([EarBootReceiver] only
 * reminds the user, it never opens the microphone).
 */
internal object AlwaysOnWake {
    const val START = "org.agentos.audio.WAKE_START"
    /** The service restarting an arm it restored after its process died (self-sent). */
    const val RESTORE = "org.agentos.audio.WAKE_RESTORE"
    const val STOP = "org.agentos.audio.WAKE_STOP"
    const val PAUSE = "org.agentos.audio.WAKE_PAUSE"
    const val RESUME = "org.agentos.audio.WAKE_RESUME"
    @Volatile var state = "off"
    @Volatile var armed = false
    private val controlToken = java.util.UUID.randomUUID().toString()
    fun action(context: Context, name: String) = Intent(context,AudioEngineService::class.java)
        .setAction(name).putExtra("wakeControlToken",controlToken)
    fun authentic(intent: Intent?) = intent?.getStringExtra("wakeControlToken")==controlToken
    fun effectiveState(enabled: Boolean): String =
        AlwaysOnWakePolicy.displayState(enabled,armed,state)
    fun label(context: Context, code: String): String {
        val name=if(code=="rearm_required") "audio_home_wake_rearm" else "audio_wake_state_"+code
        val id=context.resources.getIdentifier(name,"string",context.packageName)
        return context.getString(if(id!=0) id else context.resources.getIdentifier("audio_wake_state_unavailable","string",context.packageName))
    }
    // A provider call alone does not confer Android while-in-use microphone access.
    @Volatile var settingsForeground = false
    fun requireForeground() {
        if(!AlwaysOnWakePolicy.canConfigure(armed,settingsForeground))
            throw AudioFailure("FOREGROUND_REQUIRED","Open Taku Audio and enable wake word listening while it is visible")
    }
    fun locked(context: Context) = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
        !context.getSystemService(PowerManager::class.java).isInteractive
    fun visible(context: Context): Boolean =
        context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)==android.content.pm.PackageManager.PERMISSION_GRANTED &&
            context.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()
    fun pauseResume(context: Context, pause: Boolean) {
        context.startService(action(context,if(pause) PAUSE else RESUME))
    }
    fun control(context: Context, enabled: Boolean) {
        if(enabled) {
            if(locked(context)) throw AudioFailure("DEVICE_LOCKED", "Unlock before enabling microphone listening")
            if(!visible(context)) throw AudioFailure("PERMISSION_DENIED", "Allow microphone and notifications before enabling wake word")
        }
        val intent=action(context,if(enabled) START else STOP).putExtra("preferenceSaved",true)
        if(enabled) {
            if(!armed) {
                requireForeground()
                context.startForegroundService(intent)
            }
        } else if(state!="off") context.startService(intent)
    }
}
