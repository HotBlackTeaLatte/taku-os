// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.TenVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig

/** Process-scoped opt-in; no boot receiver, sticky restart, or persisted enabled bit. */
internal object RecordingCapture {
    private val session = RecordingSession()
    private val microphone = Any()
    private var recorder: AudioRecord? = null
    private val busyOwners = RecordingBusyOwners { wakeWorker() }
    private fun busy() = busyOwners.busy()
    @Volatile private var wakeWorker: (() -> Unit)? = null
    fun attachWake(callback: (() -> Unit)?) { wakeWorker = callback }
    private fun wakeWorker() { wakeWorker?.invoke() }
    @Volatile private var reason: String? = null
    @Volatile private var config = RecordingConfig()
    @Volatile private var active = false
    @Volatile private var interruption = 0L
    @Volatile private var tearingDown = false

    fun configure(next: RecordingConfig) { config = next }
    /** Recording keeps the microphone while it is on and not manually paused; see [AlwaysOnWakePolicy.block]. */
    fun claimsMicrophone(): Boolean = session.snapshot().claimsMicrophone
    fun settings(): RecordingConfig = config
    fun status(): JSONObject {
        val state = session.snapshot()
        val settings = config
        return JSONObject().put("enabled", state.enabled).put("recording", active)
            .put("reason", reason ?: JSONObject.NULL).put("manuallyPaused", state.manuallyPaused)
            .put("lastStopReason", state.lastStopReason ?: JSONObject.NULL)
            .put("segmentSeconds", settings.segmentSeconds).put("maxBytes", settings.maxBytes)
            .put("vad", settings.vad).put("autoTranscribe", false)
    }
    fun start(context: Context) {
        if (!RecordingArchive.unlocked(context)) throw AudioFailure("UNLOCK_REQUIRED", "Unlock the device first")
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(RecordingService.CHANNEL, "Taku recording", NotificationManager.IMPORTANCE_LOW))
        if (!manager.areNotificationsEnabled() || manager.getNotificationChannel(RecordingService.CHANNEL).importance == NotificationManager.IMPORTANCE_NONE)
            throw AudioFailure("NOTIFICATION_REQUIRED", "Enable recording notifications first")
        if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw AudioFailure("PERMISSION_DENIED", "Allow microphone access first")
        if (session.snapshot().enabled) return
        if (tearingDown) throw AudioFailure("RESOURCE_BUSY", "Wait for the prior recording to finish")
        manager.cancel(RecordingService.ID + 1)
        reason = "STARTING"
        tearingDown = true
        val token = session.start().generation
        try {
            context.startForegroundService(Intent(context, RecordingService::class.java).putExtra("generation", token))
        } catch (error: Exception) {
            session.stop("START_FAILED")
            tearingDown = false
            throw error
        }
    }

    fun command(action: String) {
        when (action) {
            "pause" -> session.pause()
            "resume" -> session.resume()
            "stop" -> session.stop()
        }
        if (action != "resume") synchronized(microphone) { releaseMic() }
        wakeWorker()
    }

    /** Each host releases only its own claim, including late close callbacks from an old service. */
    fun setBusy(owner: Any, value: Boolean) {
        synchronized(microphone) {
            busyOwners.set(owner, value)
            if (busy()) releaseMic()
        }
    }

    fun fail(code: String) {
        session.stop(code)
        synchronized(microphone) { releaseMic() }
        wakeWorker()
    }

    fun interruptCapture() = synchronized(microphone) { releaseMic() }

    private fun releaseMic() {
        val old = recorder
        recorder = null
        active = false
        if (old != null) {
            interruption++
            runCatching { old.stop() }
            runCatching { old.release() }
        }
    }

    fun serviceEnded() { tearingDown = false }

    fun isCurrent(token: Long) = session.snapshot().let { it.enabled && it.generation == token }

    fun run(service: RecordingService, token: Long, policy: () -> Boolean, update: () -> Unit) {
        val index = RecordingAccess.index(service)
        val manager = service.getSystemService(AudioManager::class.java)
        val power = service.getSystemService(PowerManager::class.java)
        val notifications = service.getSystemService(NotificationManager::class.java)
        val wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "taku:recording").apply { setReferenceCounted(false) }
        val bytes = ByteArray(1024)
        val samples = FloatArray(512)
        val ring = PcmRingBuffer()
        val gate = RecordingPolicy.VoiceGate()
        var vad: Vad? = null
        var filled = 0
        var observedInterruption = interruption
        var pending: RecordingIndex.Pending? = null
        var codec: RecordingCodec? = null
        var captureConfig = config
        var openedAt = 0L
        var lastWriteAt = 0L

        fun seal() {
            val file = pending
            val encoder = codec
            pending = null; codec = null
            if (file != null && encoder == null) file.file.delete()
            if (file != null && encoder != null) {
                try {
                    if (encoder.samples > 0) {
                        val duration = encoder.finish()
                        index.seal(file, maxOf(file.startedAt, System.currentTimeMillis()), duration)
                        check(index.rotate(config.maxBytes))
                    }
                } finally { encoder.close(); file.file.delete() }
            }
        }
        val controller = RecordingRunController(session, token,
            releaseMicrophone = { synchronized(microphone) { releaseMic() } },
            resetInput = { filled = 0; ring.clear(); gate.reset(); vad?.reset() },
            seal = ::seal, failure = ::fail)
        try {
            while (session.snapshot().let { it.enabled && it.generation == token }) {
                if (!notifications.areNotificationsEnabled() || notifications.getNotificationChannel(RecordingService.CHANNEL).importance == NotificationManager.IMPORTANCE_NONE) {
                    fail("NOTIFICATION_REQUIRED"); break
                }
                val battery = service.battery
                val call = manager.mode != AudioManager.MODE_NORMAL
                val next = controller.pauseReason(policy(), busy(), call, battery.percent, battery.charging, power.isPowerSaveMode)
                if (next != reason) { reason = next; update() }
                val currentInterruption = interruption
                val interrupted = observedInterruption != currentInterruption
                observedInterruption = currentInterruption
                if (!controller.prepare(next, interrupted)) {
                    if (wake.isHeld) wake.release()
                    Thread.sleep(400)
                    continue
                }
                if (!wake.isHeld) wake.acquire(60_000)
                val elapsed = android.os.SystemClock.elapsedRealtime()
                codec?.let { controller.checkDeadline(it.samples, elapsed - lastWriteAt, elapsed - openedAt, captureConfig) }
                if (config.vad && vad == null) {
                    val model = ModelResources.vadModel(ModelResources.root(service))
                    vad = Vad(null, VadModelConfig(SileroVadModelConfig(model.path, 0.5f, 0.25f, 0.25f, 512, 10f), TenVadModelConfig(), 16000, 1, "cpu", false))
                } else if (!config.vad && vad != null) {
                    vad.release()
                    vad = null
                    ring.clear()
                    gate.reset()
                }
                var openedMic = false
                val count = synchronized(microphone) {
                    if (busy() || !session.current(token) || !policy() || service.lowPower() || manager.mode != AudioManager.MODE_NORMAL) -1 else {
                        val capture = recorder ?: AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RecordingPolicy.RATE,
                            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                            maxOf(RecordingPolicy.RATE * 2 * 2, AudioRecord.getMinBufferSize(RecordingPolicy.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT))).also {
                            recorder = it
                            check(it.state == AudioRecord.STATE_INITIALIZED)
                            it.startRecording()
                            check(it.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                            active = true
                            openedMic = true
                        }
                        capture.read(bytes, filled, bytes.size - filled, AudioRecord.READ_NON_BLOCKING)
                    }
                }
                if (openedMic) update()
                if (count == -1 && (busy() || !session.current(token) || !policy() || service.lowPower() || manager.mode != AudioManager.MODE_NORMAL)) continue
                if (!controller.captured(count)) break
                if (count == 0) { Thread.sleep(30); continue }
                if (!session.current(token) || busy() || !policy() || service.lowPower() || manager.mode != AudioManager.MODE_NORMAL || observedInterruption != interruption) { filled = 0; continue }
                filled += count
                if (filled < bytes.size) continue
                filled = 0
                val detector = vad
                var pcm = bytes
                if (detector != null) {
                    for (i in samples.indices) {
                        samples[i] = ((bytes[i * 2].toInt() and 255) or (bytes[i * 2 + 1].toInt() shl 8)).toShort() / 32768f
                    }
                    if (!gate.accept(detector.compute(samples))) {
                        ring.write(bytes)
                        continue
                    }
                    if (ring.size > 0) {
                        pcm = ring.snapshot() + bytes
                        ring.clear()
                    }
                }
                if (codec == null) {
                    captureConfig = config
                    check(index.rotate((captureConfig.maxBytes - captureConfig.segmentSeconds * 5000L).coerceAtLeast(0)))
                    pending = index.begin((System.currentTimeMillis() - pcm.size * 1000L / (2 * RecordingPolicy.RATE)).coerceAtLeast(0))
                    codec = RecordingCodec(checkNotNull(pending).file)
                    openedAt = android.os.SystemClock.elapsedRealtime()
                }
                val encoder = checkNotNull(codec)
                encoder.append(pcm)
                lastWriteAt = android.os.SystemClock.elapsedRealtime()
                controller.checkDeadline(encoder.samples, 0, lastWriteAt - openedAt, captureConfig)
            }
        } catch (_: Exception) { fail("CAPTURE_FAILED") }
        finally {
            synchronized(microphone) { releaseMic() }
            runCatching { seal() }.onFailure { fail("STORAGE_UNAVAILABLE") }
            session.stop()
            reason = null
            pending?.file?.delete()
            runCatching { vad?.release() }
            if (wake.isHeld) wake.release()
            update()
        }
    }
}

/** Non-exported Android microphone FGS; only the unlocked confirmation screen starts it. */
class RecordingService : Service() {
    companion object { const val CHANNEL = "taku-recording"; internal const val ID = 31411 }
    @Volatile private var policy = false
    private lateinit var config: EngineConfig
    private var started = false
    @Volatile private var destroyed = false
    private var workerFinished = false
    internal data class Battery(val percent: Int = 0, val charging: Boolean = false)
    @Volatile internal var battery = Battery()
        private set
    internal fun lowPower(): Boolean {
        val state = battery
        return getSystemService(PowerManager::class.java).isPowerSaveMode || !state.charging && state.percent < 15
    }
    private lateinit var modeManager: AudioManager
    private lateinit var eventWake: PowerManager.WakeLock
    private val modeListener = AudioManager.OnModeChangedListener { mode ->
        if (mode != AudioManager.MODE_NORMAL) RecordingCapture.interruptCapture()
        if (started) eventWake.acquire(2000)
    }
    private val powerEvents = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_BATTERY_CHANGED) updateBattery(intent)
            if (lowPower()) RecordingCapture.interruptCapture()
            if (started) eventWake.acquire(2000)
        }
    }
    private fun updateBattery(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (scale > 0 && level >= 0) level * 100 / scale else 0
        battery = Battery(percent, intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        modeManager = getSystemService(AudioManager::class.java)
        eventWake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "taku:recording-events").apply { setReferenceCounted(false) }
        modeManager.addOnModeChangedListener(mainExecutor, modeListener)
        registerReceiver(powerEvents, IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply {
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }, RECEIVER_NOT_EXPORTED)?.takeIf { it.action == Intent.ACTION_BATTERY_CHANGED }?.let(::updateBattery)
        RecordingCapture.attachWake { if (!destroyed) eventWake.acquire(2000) }
        config = EngineConfig({
            if (!destroyed) {
                policy = it.optBoolean("enabled") && it.optBoolean("audioEnabled")
                if (!policy) RecordingCapture.fail("POLICY_DISABLED")
                else eventWake.acquire(2000)
            }
        }, {
            if (!destroyed) {
                policy = false
                RecordingCapture.interruptCapture()
                eventWake.acquire(2000)
            }
        })
        config.start()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action != null) {
            if (!started) { if (!RecordingCapture.status().optBoolean("enabled")) stopSelf(); return START_NOT_STICKY }
            if (started && (action != "resume" || RecordingArchive.unlocked(this))) { eventWake.acquire(2000); RecordingCapture.command(action); update() }
            return START_NOT_STICKY
        }
        if (started) return START_NOT_STICKY
        val token = intent?.getLongExtra("generation", -1L) ?: -1L
        // Fulfil the FGS start contract even if the original consent was cancelled in transit.
        // Promotion alone never starts the microphone; validate consent again afterwards.
        try {
            startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (_: Exception) { RecordingCapture.fail("START_FAILED"); stopSelf(); return START_NOT_STICKY }
        if (!RecordingCapture.isCurrent(token) || !RecordingArchive.unlocked(this)) {
            RecordingCapture.fail("START_CANCELLED"); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY
        }
        started = true
        update()
        Thread({
            try { RecordingCapture.run(this, token, { policy }, ::update) }
            catch (_: Exception) { RecordingCapture.fail("CAPTURE_FAILED") }
            finally {
                RecordingCapture.command("stop")
                mainExecutor.execute {
                    workerFinished = true
                    if (destroyed) RecordingCapture.serviceEnded() else stopSelf()
                }
            }
        }, "taku-recording").start()
        return START_NOT_STICKY
    }
    private fun action(name: String) = PendingIntent.getService(this, name.hashCode(),
        Intent(this, RecordingService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    private fun notification(): Notification {
        val status = RecordingCapture.status()
        val paused = status.optBoolean("manuallyPaused")
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Taku recording")
            .setContentText(if (status.optBoolean("recording")) "Recording microphone" else if (status.isNull("reason")) "Recording paused" else "Recording paused: " + status.getString("reason"))
            .setVisibility(Notification.VISIBILITY_PUBLIC).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, RecordingActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(Notification.Action.Builder(null, if (paused) "Resume" else "Pause", action(if (paused) "resume" else "pause")).setAuthenticationRequired(paused).build())
            .addAction(Notification.Action.Builder(null, "Stop", action("stop")).build()).build()
    }
    private fun update() { if (!destroyed) getSystemService(NotificationManager::class.java).notify(ID, notification()) }
    override fun onDestroy() {
        destroyed = true
        RecordingCapture.attachWake(null)
        if (RecordingCapture.status().optBoolean("enabled")) RecordingCapture.fail("SERVICE_STOPPED")
        config.close()
        modeManager.removeOnModeChangedListener(modeListener)
        unregisterReceiver(powerEvents)
        if (eventWake.isHeld) eventWake.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        val status = RecordingCapture.status()
        if (!status.isNull("lastStopReason")) {
            val reason = status.getString("lastStopReason")
            runCatching {
                getSystemService(NotificationManager::class.java).notify(ID + 1,
                    Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
                        .setContentTitle("Taku recording stopped").setContentText(reason)
                        .setVisibility(Notification.VISIBILITY_PUBLIC).setAutoCancel(true)
                        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, RecordingActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build())
            }
        }
        if (!started || workerFinished) RecordingCapture.serviceEnded()
        super.onDestroy()
    }
}
