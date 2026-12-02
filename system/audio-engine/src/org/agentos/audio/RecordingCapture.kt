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
    private val busyOwners = mutableSetOf<Any>()
    @Volatile private var resourcesBusy = false
    private fun busy() = resourcesBusy
    @Volatile private var reason: String? = null
    @Volatile private var config = RecordingConfig()
    @Volatile private var active = false
    @Volatile private var interruption = 0L
    @Volatile private var tearingDown = false

    fun configure(next: RecordingConfig) { config = next }
    fun settings(): RecordingConfig = config
    fun status(): JSONObject {
        val state = session.snapshot()
        val settings = config
        return JSONObject().put("enabled", state.enabled).put("recording", active)
            .put("reason", reason ?: JSONObject.NULL).put("manuallyPaused", state.manuallyPaused)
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
        reason = "STARTING"
        tearingDown = true
        val token = session.start().generation
        try {
            context.startForegroundService(Intent(context, RecordingService::class.java).putExtra("generation", token))
        } catch (error: Exception) {
            session.stop()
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
    }

    /** Each host releases only its own claim, including late close callbacks from an old service. */
    fun setBusy(owner: Any, value: Boolean) = synchronized(microphone) {
        if (value) busyOwners.add(owner) else busyOwners.remove(owner)
        resourcesBusy = busyOwners.isNotEmpty()
        if (resourcesBusy) releaseMic()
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
        try {
            while (session.snapshot().let { it.enabled && it.generation == token }) {
                if (!notifications.areNotificationsEnabled() || notifications.getNotificationChannel(RecordingService.CHANNEL).importance == NotificationManager.IMPORTANCE_NONE) break
                val battery = service.battery
                val call = manager.mode != AudioManager.MODE_NORMAL
                val next = RecordingPolicy.pauseReason(session.snapshot().manuallyPaused, policy(), busy(), call, battery.percent, battery.charging, power.isPowerSaveMode)
                if (next != reason) { reason = next; update() }
                if (next != null) {
                    synchronized(microphone) { releaseMic() }
                    filled = 0
                    ring.clear()
                    gate.reset()
                    vad?.reset()
                    seal()
                    if (wake.isHeld) wake.release()
                    Thread.sleep(400)
                    continue
                }
                if (observedInterruption != interruption) {
                    observedInterruption = interruption
                    filled = 0
                    ring.clear()
                    gate.reset()
                    vad?.reset()
                    seal()
                }
                if (!wake.isHeld) wake.acquire(60_000)
                if (config.vad && vad == null) {
                    val model = ModelResources.vadModel(ModelResources.root(service))
                    vad = Vad(null, VadModelConfig(SileroVadModelConfig(model.path, 0.5f, 0.25f, 0.25f, 512, 10f), TenVadModelConfig(), 16000, 1, "cpu", false))
                } else if (!config.vad && vad != null) {
                    vad.release()
                    vad = null
                    ring.clear()
                    gate.reset()
                }
                val count = synchronized(microphone) {
                    if (busy() || !session.current(token) || !policy() || service.lowPower() || manager.mode != AudioManager.MODE_NORMAL) -1 else {
                        val capture = recorder ?: AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RecordingPolicy.RATE,
                            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                            maxOf(6400, AudioRecord.getMinBufferSize(RecordingPolicy.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT))).also {
                            recorder = it
                            check(it.state == AudioRecord.STATE_INITIALIZED)
                            it.startRecording()
                            check(it.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                            active = true
                            update()
                        }
                        capture.read(bytes, filled, bytes.size - filled, AudioRecord.READ_NON_BLOCKING)
                    }
                }
                if (count == -1 && (busy() || !session.current(token) || !policy() || service.lowPower() || manager.mode != AudioManager.MODE_NORMAL)) continue
                check(count >= 0)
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
                }
                val encoder = checkNotNull(codec)
                encoder.append(pcm)
                if (RecordingPolicy.segmentComplete(encoder.samples, captureConfig)) seal()
            }
        } catch (_: Exception) { reason = "CAPTURE_FAILED" }
        finally {
            synchronized(microphone) { releaseMic() }
            session.stop()
            runCatching { seal() }.onFailure { reason = "STORAGE_UNAVAILABLE" }
            pending?.file?.delete()
            runCatching { vad?.release() }
            if (wake.isHeld) wake.release()
            update()
        }
    }
}

/** Non-exported Android microphone FGS; only the unlocked confirmation screen starts it. */
class RecordingService : Service() {
    companion object { const val CHANNEL = "taku-recording"; private const val ID = 31411 }
    @Volatile private var policy = false
    @Volatile private var policyKnown = false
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
        config = EngineConfig({
            policy = it.optBoolean("enabled") && it.optBoolean("audioEnabled")
            policyKnown = true
            if (!policy) RecordingCapture.command("stop")
        }, {
            policy = false
            if (policyKnown) RecordingCapture.command("stop")
        })
        config.start()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action != null) {
            if (!started) { stopSelf(); return START_NOT_STICKY }
            if (started && (action != "resume" || RecordingArchive.unlocked(this))) { eventWake.acquire(2000); RecordingCapture.command(action); update() }
            return START_NOT_STICKY
        }
        if (started) return START_NOT_STICKY
        val token = intent?.getLongExtra("generation", -1L) ?: -1L
        if (!RecordingCapture.isCurrent(token) || !RecordingArchive.unlocked(this)) {
            RecordingCapture.command("stop"); stopSelf(); return START_NOT_STICKY
        }
        started = true
        try {
            startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (_: Exception) { started = false; RecordingCapture.command("stop"); stopSelf(); return START_NOT_STICKY }
        update()
        Thread({
            try { RecordingCapture.run(this, token, { policy }, ::update) }
            catch (_: Exception) { }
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
            .setContentText(if (status.optBoolean("recording")) "Recording microphone" else "Recording paused")
            .setVisibility(Notification.VISIBILITY_PUBLIC).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, RecordingActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(Notification.Action.Builder(null, if (paused) "Resume" else "Pause", action(if (paused) "resume" else "pause")).setAuthenticationRequired(paused).build())
            .addAction(Notification.Action.Builder(null, "Stop", action("stop")).build()).build()
    }
    private fun update() { if (!destroyed) getSystemService(NotificationManager::class.java).notify(ID, notification()) }
    override fun onDestroy() {
        destroyed = true
        RecordingCapture.command("stop")
        config.close()
        modeManager.removeOnModeChangedListener(modeListener)
        unregisterReceiver(powerEvents)
        if (eventWake.isHeld) eventWake.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (!started || workerFinished) RecordingCapture.serviceEnded()
        super.onDestroy()
    }
}
