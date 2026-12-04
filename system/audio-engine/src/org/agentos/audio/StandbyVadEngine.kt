// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.PowerManager
import android.util.Log
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.TenVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Cold-standby listener: low-power `VOICE_RECOGNITION` capture with on-device Silero VAD, no provider
 * connection and no communication route. The last 1.5 s of audio stays in a [PcmRingBuffer] so the
 * words that woke Live Talk reach the provider. It yields the microphone to a real call
 * (`MODE_IN_CALL`, ringtone, another app's communication) and stops listening while other apps
 * play media, resuming afterwards. It holds a partial wake lock only while listening.
 */
internal class StandbyVadEngine(
    private val context: Context,
    private val model: File,
    private val onWake: (preroll: ByteArray) -> Unit,
    private val onPaused: (reason: String?) -> Unit,
    private val keywords: List<String>? = null,
    private val additionalYield: () -> String? = { null },
) {
    private val running = AtomicBoolean()
    private var thread: Thread? = null
    @Volatile private var wakeBuffer: WakeAudioBuffer? = null
    /** The passive recorder, so [stop] can unblock a `read()` the HAL is holding. */
    @Volatile private var activeRecorder: AudioRecord? = null
    private val manager = context.getSystemService(AudioManager::class.java)
    private val lock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "taku:live-standby").apply { setReferenceCounted(false) }

    fun start() {
        if(!running.compareAndSet(false, true)) return
        lock.acquire(MAX_WAKE_LOCK_MS)
        thread = Thread({ listen() }, "audio-live-standby").also { it.start() }
    }

    /** Stops listening and discards any pending wake audio. */
    fun stop() {
        stopCapture()
        wakeBuffer?.invalidate();wakeBuffer=null
    }

    /** Transfer the accepted audio once, only after the passive recorder has been released. */
    fun takeWakeAudio(): ByteArray {
        if(yieldReason()!=null) {
            val released=stopCapture();wakeBuffer?.invalidate();wakeBuffer=null
            if(!released)throw AudioFailure("CAPTURE_FAILED","Wake microphone did not stop")
            throw AudioFailure("WAKE_CAPTURE_EXPIRED","Wake audio was interrupted; say the wake word again")
        }
        if(!stopCapture()) { wakeBuffer?.invalidate();throw AudioFailure("CAPTURE_FAILED","Wake microphone did not stop") }
        if(yieldReason()!=null) { wakeBuffer?.invalidate();throw AudioFailure("WAKE_CAPTURE_EXPIRED","Wake audio was interrupted; say the wake word again") }
        val buffer=wakeBuffer;wakeBuffer=null
        return buffer?.take() ?: throw AudioFailure("WAKE_CAPTURE_EXPIRED","Wake audio was interrupted; say the wake word again")
    }

    private fun stopCapture(): Boolean {
        running.set(false)
        runCatching { activeRecorder?.stop() }
        val worker=thread
        if(worker!=null && worker!==Thread.currentThread()) { worker.interrupt();runCatching { worker.join(1000) } }
        val released=worker?.isAlive!=true
        if(released)thread=null
        runCatching { if(lock.isHeld)lock.release() }
        return released
    }

    /** Why the microphone must be left alone right now, or null when passive listening may run. */
    fun yieldReason(): String? = additionalYield() ?: when {
        manager.mode == AudioManager.MODE_IN_CALL || manager.mode == AudioManager.MODE_RINGTONE -> "CALL"
        manager.mode == AudioManager.MODE_IN_COMMUNICATION -> "CALL"
        manager.isMusicActive -> "MEDIA"
        else -> null
    }

    private fun listen() {
        val vad = try {
            Vad(null, VadModelConfig(SileroVadModelConfig(model.path, 0.5f, 0.25f, 0.25f, WINDOW, 10f), TenVadModelConfig(), 16000, 1, "cpu", false))
        } catch(error: Throwable) {
            Log.w("AudioLive", "standby vad unavailable ${error.javaClass.simpleName}")
            running.set(false); runCatching { if(lock.isHeld) lock.release() }; onPaused("VAD_UNAVAILABLE"); return
        }
        val ring = PcmRingBuffer()
        val detector = LiveStandbyPolicy.WakeDetector(WINDOW * 1000 / 16000)
        val keywordGate = KeywordWindow()
        var kws: StandbyKeywordSpotter? = null
        val bytes = ByteArray(WINDOW * 2)
        val samples = FloatArray(WINDOW)
        var recorder: AudioRecord? = null
        var paused: String? = null
        var renewed = System.currentTimeMillis()
        try {
            if(keywords != null) kws = StandbyKeywordSpotter(ModelResources.root(context), keywords, context.cacheDir)
            while(running.get()) {
                val reason = yieldReason()
                if(reason != null) {
                    if(wakeBuffer!=null) { wakeBuffer?.invalidate();break }
                    if(paused != reason) { recorder?.let { runCatching { it.stop() }; it.release() }; recorder = null; activeRecorder = null; paused = reason; onPaused(reason) }
                    runCatching { if(lock.isHeld) lock.release() }; Thread.sleep(POLL_MS); continue
                }
                if(!lock.isHeld || System.currentTimeMillis() - renewed >= RENEW_MS) { renewed = System.currentTimeMillis(); lock.acquire(MAX_WAKE_LOCK_MS) }
                if(paused != null) { paused = null; onPaused(null) }
                val capture = recorder ?: AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(WINDOW * 8, AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT))).also {
                    if(it.state != AudioRecord.STATE_INITIALIZED) { it.release(); throw AudioFailure("CAPTURE_FAILED", "Standby microphone could not start") }
                    recorder = it; activeRecorder = it; if(!running.get()) throw InterruptedException(); it.startRecording(); ring.clear(); detector.reset(); vad.reset(); keywordGate.reset(); kws?.reset()
                }
                if(capture.activeRecordingConfiguration?.isClientSilenced == true)
                    throw AudioFailure("CAPTURE_FAILED","Standby microphone is silenced")
                var read = 0
                while(read < bytes.size && running.get()) {
                    val count = capture.read(bytes, read, bytes.size - read)
                    if(!running.get()) { if(count>0)read+=count;break }
                    if(count < 0) throw AudioFailure("CAPTURE_FAILED", "Standby microphone failed")
                    read += count
                }
                val pending=wakeBuffer
                if(pending!=null) {
                    if(read>0 && !pending.append(bytes,read-read%2))break
                    if(!running.get())break
                    continue
                }
                if(!running.get()) break
                ring.write(bytes)
                var sum = 0.0
                for(i in 0 until WINDOW) {
                    val sample = ((bytes[i * 2].toInt() and 255) or (bytes[i * 2 + 1].toInt() shl 8)).toShort().toInt()
                    samples[i] = sample / 32768f; sum += sample.toDouble() * sample
                }
                val probability = vad.compute(samples)
                val rms = sqrt(sum / WINDOW)
                val hit = if(kws == null) detector.accept(probability, rms) else {
                    when(keywordGate.next(probability >= LiveStandbyPolicy.WakeDetector.SPEECH_PROBABILITY &&
                            rms >= LiveStandbyPolicy.WakeDetector.NEAR_FIELD_RMS)) {
                        KeywordWindow.Feed.Skip -> false
                        KeywordWindow.Feed.Start -> kws.accept(ring.snapshot().let { it.copyOfRange(maxOf(0,it.size-20_480),it.size) }.toSamples())
                        KeywordWindow.Feed.Continue -> kws.accept(samples)
                        KeywordWindow.Feed.Reset -> kws.accept(samples).also { kws.reset() }
                    }
                }
                if(hit && running.get() && yieldReason() == null) {
                    // Continue a bounded local capture while the provider connects. The Live driver
                    // claims the buffer and releases this microphone before starting its AEC route.
                    val prefix=ring.snapshot()
                    wakeBuffer=WakeAudioBuffer(prefix)
                    onWake(prefix)
                }
            }
        } catch(_: InterruptedException) {
        } catch(error: Throwable) {
            Log.w("AudioLive", "standby listen failure=${(error as? AudioFailure)?.code ?: error.javaClass.simpleName}")
            wakeBuffer?.invalidate();running.set(false); onPaused((error as? AudioFailure)?.code ?: "CAPTURE_FAILED")
        } finally {
            running.set(false)
            recorder?.let { runCatching { it.stop() }; it.release() }
            activeRecorder = null
            runCatching { kws?.close() }
            runCatching { vad.release() }
            runCatching { if(lock.isHeld) lock.release() }
        }
    }

    private fun ByteArray.toSamples(): FloatArray = FloatArray(size / 2) { i ->
        ((this[i*2].toInt() and 255) or (this[i*2+1].toInt() shl 8)).toShort() / 32768f
    }

    companion object {
        /** Silero VAD window at 16 kHz (32 ms). */
        const val WINDOW = 512
        const val POLL_MS = 500L
        /** The listener renews this lease every [RENEW_MS]; the cap keeps a stuck listener from holding the CPU. */
        const val MAX_WAKE_LOCK_MS = 5L * 60 * 1000
        const val RENEW_MS = 60_000L
    }
}
