// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.AudioTimestamp
import android.os.PowerManager
import android.os.Process
import android.util.Log
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.TenVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

/**
 * The Ear: low-power `VOICE_RECOGNITION` capture with on-device Silero VAD (and the keyword spotter
 * in keyword mode), no provider connection and no communication route. Always-on wake and Live
 * Talk's cold standby both listen through this one implementation, one instance at a time.
 *
 * Capture and inference run on separate threads. The reader runs at audio priority with about two
 * seconds of `AudioRecord` buffer and only copies 32 ms windows into a [PcmFrameQueue]; VAD and
 * keyword decoding (which can take hundreds of milliseconds per window while the screen is off) run
 * on the inference thread, so a slow decode no longer overflows the record buffer.
 *
 * The last 1.5 s of audio stays in a [PcmRingBuffer] so the words that woke Live Talk reach the
 * provider. It yields the microphone to a real call (`MODE_IN_CALL`, ringtone, another app's
 * communication) and stops listening while other apps play media, resuming afterwards. It holds a
 * partial wake lock only while listening.
 */
internal class StandbyVadEngine(
    private val context: Context,
    private val model: File,
    private val onWake: (preroll: ByteArray) -> Unit,
    private val onPaused: (reason: String?) -> Unit,
    private val keywords: List<String>? = null,
    private val additionalYield: () -> String? = { null },
    /** `always_on` or `cold_standby`, for [EarDiagnostics] only. */
    private val source: String = "cold_standby",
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
        thread = Thread({ listen() }, "audio-ear-capture").also { it.start() }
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

    /** Stops the reader; its exit drains the queue into a pending wake command and ends inference. */
    private fun stopCapture(): Boolean {
        running.set(false)
        runCatching { activeRecorder?.stop() }
        val worker=thread
        if(worker!=null && worker!==Thread.currentThread()) { worker.interrupt();runCatching { worker.join(STOP_JOIN_MS) } }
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

    /** Reader thread: owns the recorder, never runs a model. */
    private fun listen() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        val queue = PcmFrameQueue(QUEUE_WINDOWS)
        val failure = AtomicReference<String?>()
        val ready = CountDownLatch(1)
        val readerDone = AtomicBoolean()
        val inference = Thread({ infer(queue, ready, readerDone, failure) }, "audio-ear-infer").also { it.start() }
        var recorder: AudioRecord? = null
        var paused: String? = null
        var renewed = System.currentTimeMillis()
        val timestamp = AudioTimestamp()
        var framesRead = 0L
        var lagBaseline = -1L
        var checkedAt = 0L
        var droppedSeen = 0L
        val bytes = ByteArray(WINDOW * 2)
        try {
            // Models load before the microphone opens, so loading never counts as dropped audio.
            if(!ready.await(MODEL_LOAD_MS, TimeUnit.MILLISECONDS)) throw AudioFailure("KWS_UNAVAILABLE", "Wake model did not load")
            failure.get()?.let { throw AudioFailure(it, "Wake model unavailable") }
            while(running.get()) {
                failure.get()?.let { throw AudioFailure(it, "Wake inference failed") }
                val reason = yieldReason()
                if(reason != null) {
                    if(wakeBuffer!=null) { wakeBuffer?.invalidate();break }
                    if(paused != reason) { recorder?.let { runCatching { it.stop() }; it.release() }; recorder = null; activeRecorder = null; paused = reason; onPaused(reason) }
                    runCatching { if(lock.isHeld) lock.release() }; Thread.sleep(POLL_MS); continue
                }
                if(!lock.isHeld || System.currentTimeMillis() - renewed >= RENEW_MS) { renewed = System.currentTimeMillis(); lock.acquire(MAX_WAKE_LOCK_MS) }
                if(paused != null) { paused = null; onPaused(null) }
                val capture = recorder ?: AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(RECORD_BUFFER_BYTES, AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT))).also {
                    if(it.state != AudioRecord.STATE_INITIALIZED) { it.release(); throw AudioFailure("CAPTURE_FAILED", "Standby microphone could not start") }
                    recorder = it; activeRecorder = it; if(!running.get()) throw InterruptedException(); it.startRecording(); queue.reset()
                    framesRead = 0L; lagBaseline = -1L; checkedAt = System.currentTimeMillis()
                    EarDiagnostics.captureStarted(source)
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
                if(read > 0) queue.push(bytes, read - read % 2)
                framesRead += read / 2
                val now = System.currentTimeMillis()
                if(now - checkedAt >= HEALTH_CHECK_MS) {
                    checkedAt = now
                    if(queue.dropped > droppedSeen) {
                        EarDiagnostics.dropped(queue.dropped - droppedSeen, queue.highWater)
                        Log.w("AudioLive", "ear source=$source dropped=${queue.dropped - droppedSeen} queueHighWater=${queue.highWater}")
                        droppedSeen = queue.dropped
                    } else EarDiagnostics.queueDepth(queue.highWater)
                    // Frames the HAL captured but this client never read mean the record buffer overflowed.
                    if(capture.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                        val lag = timestamp.framePosition - framesRead
                        if(lagBaseline < 0) lagBaseline = lag
                        else if(lag - lagBaseline > capture.bufferSizeInFrames) {
                            EarDiagnostics.overrun(); lagBaseline = lag
                            Log.w("AudioLive", "ear source=$source record overrun")
                        }
                    }
                }
            }
            // Inference stops the loop when it fails; report that like a capture failure.
            failure.get()?.let { throw AudioFailure(it, "Wake inference failed") }
        } catch(_: InterruptedException) {
        } catch(error: Throwable) {
            val code = (error as? AudioFailure)?.code ?: "CAPTURE_FAILED"
            Log.w("AudioLive", "standby listen failure=$code")
            EarDiagnostics.captureFailed(code)
            wakeBuffer?.invalidate();running.set(false); onPaused(code)
        } finally {
            running.set(false)
            recorder?.let { runCatching { it.stop() }; it.release() }
            activeRecorder = null
            // Inference appends every queued window to a pending wake command, then exits. [stop]
            // interrupts this thread to break a sleep; clear that so the join below really waits.
            // The recorder stop can end the loop before that interrupt is delivered, so it may also
            // arrive during the join: keep waiting, or a complete wake command is thrown away.
            Thread.interrupted()
            readerDone.set(true); queue.wake()
            val joinDeadline = System.nanoTime() + INFER_JOIN_MS * 1_000_000L
            while(inference.isAlive) {
                val left = (joinDeadline - System.nanoTime()) / 1_000_000L
                if(left <= 0L) break
                try { inference.join(left) } catch(_: InterruptedException) { }
            }
            if(inference.isAlive) { inference.interrupt(); wakeBuffer?.invalidate() }
            runCatching { if(lock.isHeld) lock.release() }
        }
    }

    /** Inference thread: VAD, keyword decoding and the wake decision. */
    private fun infer(queue: PcmFrameQueue, ready: CountDownLatch, readerDone: AtomicBoolean, failure: AtomicReference<String?>) {
        val vad = try {
            Vad(null, VadModelConfig(SileroVadModelConfig(model.path, 0.5f, 0.25f, 0.25f, WINDOW, 10f), TenVadModelConfig(), 16000, 1, "cpu", false))
        } catch(error: Throwable) {
            Log.w("AudioLive", "standby vad unavailable ${error.javaClass.simpleName}")
            failure.set("VAD_UNAVAILABLE"); ready.countDown(); return
        }
        var kws: StandbyKeywordSpotter? = null
        try {
            if(keywords != null) kws = try { StandbyKeywordSpotter(ModelResources.root(context), keywords, context.cacheDir) } catch(error: Throwable) {
                Log.w("AudioLive", "standby kws unavailable ${error.javaClass.simpleName}")
                failure.set("KWS_UNAVAILABLE"); return
            }
            ready.countDown()
            val ring = PcmRingBuffer()
            val detector = LiveStandbyPolicy.WakeDetector(WINDOW * 1000 / 16000)
            val keywordGate = KeywordWindow()
            val samples = FloatArray(WINDOW)
            while(true) {
                val frame = queue.take(TAKE_WAIT_MS)
                if(frame == null) { if(readerDone.get()) break; continue }
                if(frame.reset) { ring.clear(); detector.reset(); vad.reset(); keywordGate.reset(); kws?.reset(); continue }
                val pending = wakeBuffer
                if(pending != null) {
                    // A hole in the command, or more than the buffer holds, fails the wake instead of sending part of it.
                    if(frame.gapBefore || !pending.append(frame.data, frame.count)) { pending.invalidate(); running.set(false) }
                    continue
                }
                if(!running.get() || frame.count < WINDOW * 2) continue
                // Audio before this window was dropped: start detection afresh rather than across the hole.
                if(frame.gapBefore) { ring.clear(); detector.reset(); vad.reset(); keywordGate.reset(); kws?.reset() }
                val bytes = frame.data
                ring.write(bytes)
                var sum = 0.0
                for(i in 0 until WINDOW) {
                    val sample = ((bytes[i * 2].toInt() and 255) or (bytes[i * 2 + 1].toInt() shl 8)).toShort().toInt()
                    samples[i] = sample / 32768f; sum += sample.toDouble() * sample
                }
                val probability = vad.compute(samples)
                val rms = sqrt(sum / WINDOW)
                val speech = probability >= LiveStandbyPolicy.WakeDetector.SPEECH_PROBABILITY && rms >= LiveStandbyPolicy.WakeDetector.NEAR_FIELD_RMS
                EarDiagnostics.window(speech)
                val hit = if(kws == null) detector.accept(probability, rms) else {
                    val began = System.nanoTime()
                    val feed = keywordGate.next(speech)
                    val matched = when(feed) {
                        KeywordWindow.Feed.Skip -> false
                        KeywordWindow.Feed.Start -> { EarDiagnostics.keywordWindow(); kws.accept(ring.snapshot().let { it.copyOfRange(maxOf(0,it.size-KEYWORD_PREROLL_BYTES),it.size) }.toSamples()) }
                        KeywordWindow.Feed.Continue -> kws.accept(samples)
                        KeywordWindow.Feed.Reset -> kws.accept(samples).also { if(!it) EarDiagnostics.keywordMiss(); kws.reset() }
                    }
                    if(feed != KeywordWindow.Feed.Skip && System.nanoTime() - began > SLOW_DECODE_NS) EarDiagnostics.keywordSlow()
                    if(matched) { keywordGate.reset(); kws.reset() }
                    matched
                }
                if(hit && running.get() && yieldReason() == null) {
                    // Continue a bounded local capture while the provider connects. The Live driver
                    // claims the buffer and releases this microphone before starting its AEC route.
                    val prefix=ring.snapshot()
                    wakeBuffer=WakeAudioBuffer(prefix)
                    EarDiagnostics.hit(source, kws != null, System.currentTimeMillis())
                    Log.i("AudioLive", "ear source=$source wake hit keyword=${kws != null}")
                    onWake(prefix)
                }
            }
        } catch(_: InterruptedException) {
        } catch(error: Throwable) {
            failure.compareAndSet(null, (error as? AudioFailure)?.code ?: "CAPTURE_FAILED")
            running.set(false)
        } finally {
            ready.countDown()
            runCatching { kws?.close() }
            runCatching { vad.release() }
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
        /** Two seconds of 16 kHz PCM16 in the record buffer: a screen-off scheduling gap no longer overflows it. */
        const val RECORD_BUFFER_BYTES = 16000 * 2 * 2
        /** Two seconds of 32 ms windows between the reader and inference. */
        const val QUEUE_WINDOWS = 64
        /** Audio fed to the keyword spotter when speech starts (640 ms before the first speech window). */
        const val KEYWORD_PREROLL_BYTES = 20_480
        const val TAKE_WAIT_MS = 100L
        const val MODEL_LOAD_MS = 15_000L
        /** The reader waits this long for inference to drain; [stop] waits a little longer for the reader. */
        const val INFER_JOIN_MS = 1_500L
        const val STOP_JOIN_MS = 2_500L
        const val HEALTH_CHECK_MS = 1_000L
        /** One keyword decode slower than its own audio (the 640 ms start feed) means inference is falling behind. */
        const val SLOW_DECODE_NS = 640_000_000L
    }
}
