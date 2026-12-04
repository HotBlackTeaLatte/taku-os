// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.Log

/**
 * The armed always-on wake survives its process, not a reboot. Stored in device-protected storage
 * with the boot it was armed in; see [EarRestore] for how the two are compared.
 */
internal class EarStore(context: Context) {
    private val prefs = context.createDeviceProtectedStorageContext().getSharedPreferences("ear", Context.MODE_PRIVATE)
    val armed: Boolean get() = prefs.getBoolean("armed", false)
    val boot: Int get() = prefs.getInt("boot", -1)
    /** The boot in which the re-enable reminder was last shown. */
    val reminded: Int get() = prefs.getInt("reminded", -1)
    fun arm(boot: Int) { prefs.edit().putBoolean("armed", true).putInt("boot", boot).remove("reminded").commit() }
    fun clear() { prefs.edit().putBoolean("armed", false).remove("boot").remove("reminded").commit() }
    fun markReminded(boot: Int) { prefs.edit().putInt("reminded", boot).commit() }

    /** After a reboot: remind once in this boot; never arms. Returns whether a reminder was posted. */
    fun remindIfNeeded(context: Context): Boolean {
        val current = bootCount(context)
        val decision = EarRestore.decide(armed, boot, current)
        if (!EarRestore.remind(decision, reminded, current)) return false
        markReminded(current)
        LiveTransitionLog.shared(context).record("wake", "rearm_required", "reboot")
        EarReminder.post(context)
        return true
    }

    companion object {
        fun bootCount(context: Context): Int = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }
}

/** After a reboot, a wake the user had armed asks once to be enabled again; one tap opens and re-arms it. */
internal object EarReminder {
    private const val CHANNEL = "audio-wake-rearm"
    private const val ID = 101
    const val EXTRA_REARM = "org.agentos.audio.extra.REARM_WAKE"

    fun post(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, AlwaysOnWake.label(context, "rearm_channel"), NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(context, 4, Intent(context, AudioHomeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(EXTRA_REARM, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(AlwaysOnWake.label(context, "rearm_title")).setContentText(AlwaysOnWake.label(context, "rearm_text"))
            .setContentIntent(open).setAutoCancel(true).setVisibility(Notification.VISIBILITY_PUBLIC).build()
        runCatching { nm.notify(ID, notification) }.onFailure { Log.w("AudioWake", "rearm reminder failed ${it.javaClass.simpleName}") }
    }

    fun dismiss(context: Context) { runCatching { context.getSystemService(NotificationManager::class.java).cancel(ID) } }
}

/** Never arms the microphone at boot (decision B); it only reminds the user when a wake was armed before. */
class EarBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        EarStore(context).remindIfNeeded(context)
    }
}

/** Plays the [WakeFeedback] cue: short and quiet, never in silent mode or Do Not Disturb. */
internal object WakeCue {
    fun play(context: Context) {
        val audio = context.getSystemService(AudioManager::class.java)
        val filter = context.getSystemService(NotificationManager::class.java).currentInterruptionFilter
        when (WakeFeedback.cue(audio.ringerMode, filter)) {
            WakeFeedback.Cue.Tone -> runCatching {
                val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60)
                tone.startTone(ToneGenerator.TONE_PROP_ACK, 120)
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ tone.release() }, 400)
            }
            WakeFeedback.Cue.Vibrate -> runCatching {
                context.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
            }
            WakeFeedback.Cue.None -> Unit
        }
    }
}
