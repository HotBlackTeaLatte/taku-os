// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.log10
import kotlin.math.sqrt

/** One generated reply as it moves through the shared playback queue. */
internal open class LiveOutputTurn(val id: String, val inputId: String?) {
    val text = StringBuilder()
    var final = false
    var interrupted = false
    var speaking = false
    var complete = false
    var pendingBytes = 0
    var endFrame = 0L
    /** [LiveAudioIo] written-frame position of this turn's first PCM byte, or -1 before any audio. */
    var startFrame = -1L
    /** End frame of this turn's last acknowledged chunk, or -1 when none has been acknowledged. */
    var ackedFrame = -1L
}

/**
 * Communication route, echo-cancelled capture, local voice activity and paced playback for one
 * Live Talk lease. Every method except [stopNow] runs on the owning driver's worker thread.
 */
internal class LiveAudioIo(
    private val context: Context,
    private val failure: AtomicReference<String?>,
    private val stopped: AtomicBoolean,
    private val allowed: () -> Boolean,
    private val listener: Listener,
    /** Provider output PCM rate. Grok and Gemini stream 24 kHz; MOSS-Live negotiates 48 kHz or 24 kHz. */
    private val outputSampleRate: Int = 24000,
) {
    interface Listener {
        fun emit(event: LiveAudioEvent)
        fun level(level: Float, frames: Int)
        /** Sends one captured PCM block; returns whether the provider accepted it. */
        fun upload(bytes: ByteArray, count: Int): Boolean
        fun localSpeechStarted()
        fun localSpeechMayEnd(): Boolean = true
        fun speechChanged(active: Boolean) {}
        /** A final reply finished playing (or completed without audio). */
        fun remember(turn: LiveOutputTurn) {}
        /** Every frame of a chunk enqueued with an [PlaybackChunkAck] has left the speaker. */
        fun chunkPlayed(ack: PlaybackChunkAck) {}
        /** A complete, uninterrupted turn that produced audio has finished playing. */
        fun turnPlayed(turn: LiveOutputTurn) {}
    }

    private val lock = ReentrantLock()
    private val manager = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes).setOnAudioFocusChangeListener { change ->
            if(change < 0) failure.compareAndSet(null, "AUDIO_FOCUS_LOST")
        }.build()
    // Callback payloads can be stale by the time they run; every handler re-reads the actual device.
    private val deviceListener = AudioManager.OnCommunicationDeviceChangedListener { reconcile("platform_changed") }
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = reconcile("device_added", arrivals = true)
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = reconcile("device_removed", removed.mapTo(HashSet()) { it.id })
    }
    /**
     * Communication device ids already accounted for; a headset outside this set is a new arrival.
     * Only the device-added and device-removed callbacks change it, so a platform report handled
     * first cannot swallow a headset whose added callback is still queued.
     */
    private var knownDevices = emptySet<Int>()
    /**
     * A selection the platform accepted but had not applied yet, made while [from] was the actual
     * device. [announce] reports the switch once the actual device becomes [device].
     */
    private class Selection(val device: LiveAudioRoute.Device, val from: Int?, val reason: String, val announce: Boolean)
    private var applying: Selection? = null
    /** Route switch confirmed on the main thread, reported by the worker on its next [capture]. */
    private val pendingRoute = AtomicReference<LiveAudioEvent.Route?>()
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var player: AudioTrack? = null
    @Volatile private var routeDevice = 0
    private var echo: AcousticEchoCanceler? = null
    private var oldMode = AudioManager.MODE_NORMAL
    private var oldDevice: AudioDeviceInfo? = null
    private var routeOwned = false
    private var focusOwned = false
    private var deviceListenerAdded = false
    private var deviceCallbackAdded = false

    val outputs = ArrayDeque<LiveOutputTurn>()
    private val pcm = ArrayDeque<PcmChunk>()
    private var queuedBytes = 0
    private var writtenFrames = 0L
    private var backlogSince = 0L
    private val captureBuffer = ByteArray(1280)
    var speaking = false
        private set
    private var voicedFrames = 0
    private var quietFrames = 0
    private var noiseRms = 100.0
    private var lastCapture = 0L
    private var lastHealthCheck = 0L
    var capturedFrames = 0L
        private set
    var uploadedFrames = 0L
        private set
    var playbackFrames = 0L
        private set
    private var meterFrames = 0
    private var meterSquares = 0.0

    private class PcmChunk(val turn: LiveOutputTurn, val bytes: ByteArray, val ack: PlaybackChunkAck?, var offset: Int = 0)
    private class InFlightChunk(val turn: LiveOutputTurn, val ack: PlaybackChunkAck, val endFrame: Long)
    /** Fully written chunks awaiting playback, in write order; only these may be acknowledged. */
    private val inFlightChunks = ArrayDeque<InFlightChunk>()

    /** A recorder exists (prepared or capturing); the legacy [start] path checks this. */
    val active get() = recorder != null
    /** The recorder is actually recording (started by [startCapture]). */
    val capturing get() = recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING
    /** Route, focus, echo-cancelled recorder and output track exist; the microphone is not recording yet. */
    val prepared get() = recorder != null && player != null
    /** Current output track rate; [reconfigureOutputRate] changes it. */
    var outputRate = outputSampleRate
        private set
    /** Milliseconds [prepare] spent on focus/mode/route, recorder + echo canceller, and the output track. */
    var routeMs: Long? = null
        private set
    var recordAecMs: Long? = null
        private set
    var trackMs: Long? = null
        private set

    /** Stops capture and output from any thread without waiting for the worker. */
    fun stopNow() {
        if(!lock.tryLock()) return
        try {
            runCatching { recorder?.stop() }
            runCatching { player?.pause(); player?.flush() }
        } finally { lock.unlock() }
    }

    /** Prepares and starts capture in one step (providers that do not overlap setup with the network). */
    fun start() {
        if(!prepared) prepare()
        startCapture()
    }

    /**
     * Takes focus, the communication route, a hardware echo-cancelled recorder and the output track,
     * without starting the recorder: no microphone indicator and no buffer that fills before the
     * provider is ready. Runs on the owning worker only; [release] undoes every step taken.
     */
    fun prepare() {
        check(!prepared) { "Live audio is already prepared" }
        if(!AcousticEchoCanceler.isAvailable()) throw AudioFailure("AEC_UNAVAILABLE", "This device cannot enable echo cancellation")
        val began = SystemClock.elapsedRealtime()
        oldMode = manager.mode; oldDevice = manager.communicationDevice
        if(oldMode == AudioManager.MODE_IN_CALL || oldMode == AudioManager.MODE_IN_COMMUNICATION)
            throw AudioFailure("RESOURCE_BUSY", "A call is using audio resources")
        if(manager.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            throw AudioFailure("RESOURCE_BUSY", "Audio focus is unavailable")
        focusOwned = true
        routeOwned = true
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        val devices = manager.availableCommunicationDevices
        val available = devices.map { LiveAudioRoute.Device(it.id, it.type) }
        val chosen = LiveAudioRoute.choose(available, oldDevice?.id ?: 0)
            ?: throw AudioFailure("AUDIO_ROUTE_UNAVAILABLE", "No communication output is available")
        val selected = devices.first { it.id == chosen.id }
        if(!manager.setCommunicationDevice(selected)) throw AudioFailure("AUDIO_ROUTE_UNAVAILABLE", "Communication audio route could not be selected")
        lock.withLock {
            routeDevice = selected.id
            knownDevices = available.mapTo(HashSet()) { it.id }
            applying = if(manager.communicationDevice?.id == selected.id) null else Selection(chosen, oldDevice?.id, "open", announce = false)
        }
        manager.addOnCommunicationDeviceChangedListener(context.mainExecutor, deviceListener)
        deviceListenerAdded = true
        // Registration replays every present device as "added"; they are all known, so nothing switches.
        manager.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
        deviceCallbackAdded = true
        Log.i("AudioLive", "route device=${LiveAudioRoute.name(selected.type)} reason=open")
        val routed = SystemClock.elapsedRealtime()
        routeMs = routed - began
        val minimum = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if(minimum <= 0) throw AudioFailure("CAPTURE_FAILED", "Microphone PCM format is unavailable")
        val capture = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(6400, minimum))
        recorder = capture
        if(capture.state != AudioRecord.STATE_INITIALIZED) throw AudioFailure("CAPTURE_FAILED", "Microphone could not initialize")
        // Hardware echo cancellation only; no software canceller is substituted.
        echo = AcousticEchoCanceler.create(capture.audioSessionId)
        if(echo?.setEnabled(true) != AudioEffect.SUCCESS || echo?.enabled != true)
            throw AudioFailure("AEC_UNAVAILABLE", "Microphone echo cancellation could not be enabled")
        val recordReady = SystemClock.elapsedRealtime()
        recordAecMs = recordReady - routed
        player = buildTrack(outputRate)
        trackMs = SystemClock.elapsedRealtime() - recordReady
    }

    private fun buildTrack(rate: Int): AudioTrack {
        val trackMinimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if(trackMinimum <= 0) throw AudioFailure("PLAYBACK_FAILED", "Live output PCM format is unavailable")
        val track = AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(rate / 5, trackMinimum)).build()
        if(track.state != AudioTrack.STATE_INITIALIZED) { runCatching { track.release() }; throw AudioFailure("PLAYBACK_FAILED", "Live output could not initialize") }
        return track
    }

    /**
     * Rebuilds only the output track when the provider negotiated a different rate; route, focus,
     * recorder and echo canceller stay. Nothing may be queued yet (called before capture starts).
     */
    fun reconfigureOutputRate(rate: Int) {
        if(rate == outputRate && player != null) return
        check(pcm.isEmpty() && outputs.isEmpty()) { "Output rate changes only before playback" }
        val previous = player
        player = null
        previous?.let { lock.withLock { runCatching { it.release() } } }
        outputRate = rate
        player = buildTrack(rate)
    }

    /**
     * Follows headsets and USB audio while Live runs, on the main thread (audio callbacks). A newly
     * connected headset takes over, a device the platform switched to is kept unless it is the
     * earpiece, and a device that disappears falls back to the next best one. Only when no usable
     * device accepts the route does Live end, with `AUDIO_ROUTE_UNAVAILABLE`. [release] holds [lock]
     * while it gives the route back, so nothing is switched after that.
     */
    private fun routing(): Boolean = routeOwned && routeDevice != 0 && !stopped.get()

    /**
     * Brings the route in line with the actual communication device, read now rather than taken
     * from the callback. Android sends no callback when a selection does not change the device, so
     * nothing here waits for an echo of our own selection.
     */
    private fun reconcile(reason: String, removed: Set<Int> = emptySet(), arrivals: Boolean = false) {
        lock.withLock {
            if(!routing()) return
            knownDevices = knownDevices - removed
            val devices = runCatching { manager.availableCommunicationDevices }.getOrElse { return }
            val available = devices.map { LiveAudioRoute.Device(it.id, it.type) }
            // Registration replays every present device; they are all known, so nothing switches.
            val arrival = if(arrivals) LiveAudioRoute.arrived(knownDevices, available) else null
            if(arrivals) knownDevices = knownDevices + available.map { it.id }
            val reported = runCatching { manager.communicationDevice }.getOrElse { return }
            val actual = reported?.let { device -> available.firstOrNull { it.id == device.id } }
            val usable = actual != null && LiveAudioRoute.usable(actual.type)
            if(arrival != null && arrival.id != routeDevice) return reroute(devices, arrival, reason)
            val pending = applying
            if(pending != null) {
                if(actual?.id == pending.device.id) {
                    applying = null
                    if(pending.announce) announce(pending.device, pending.reason)
                    return
                }
                // Not applied yet: the actual device is still the one it replaces (even the earpiece, or a
                // device that just left), and the target is still there. Accepted is not failed; keep waiting.
                if(reported?.id == pending.from && available.any { it.id == pending.device.id }) return
                applying = null
                // The user or platform picked another usable device meanwhile: keep it.
                if(usable && actual!!.id != pending.from) return adopt(actual, reason)
                // Applying failed (earpiece, nothing, or the device left): try the others.
                return reroute(devices, null, reason, refused = setOf(pending.device.id))
            }
            if(actual != null && actual.id == routeDevice) return
            if(usable) return adopt(actual!!, reason)
            reroute(devices, null, reason)
        }
    }

    private fun adopt(device: LiveAudioRoute.Device, reason: String) {
        if(device.id == routeDevice) return
        routeDevice = device.id
        Log.i("AudioLive", "route device=${LiveAudioRoute.name(device.type)} reason=$reason adopted=true")
        announce(device, reason)
    }

    /**
     * Picks and applies a route under [lock]. A device the platform refuses (it may vanish between
     * reading the list and selecting it) is skipped and the list re-read, a bounded number of times.
     */
    private fun reroute(first: List<AudioDeviceInfo>, prefer: LiveAudioRoute.Device?, reason: String, refused: Set<Int> = emptySet()) {
        val skipped = HashSet(refused)
        var devices = first
        repeat(MAX_ROUTE_ATTEMPTS) {
            val available = devices.filter { it.id !in skipped }.map { LiveAudioRoute.Device(it.id, it.type) }
            val chosen = LiveAudioRoute.choose(available, routeDevice, prefer) ?: return routeUnavailable(reason)
            val before = runCatching { manager.communicationDevice?.id }.getOrNull()
            if(before == chosen.id) { applying = null; adopt(chosen, reason); return }
            val info = devices.first { it.id == chosen.id }
            if(runCatching { manager.setCommunicationDevice(info) }.getOrDefault(false)) {
                val announce = chosen.id != routeDevice
                routeDevice = chosen.id
                val applied = runCatching { manager.communicationDevice?.id }.getOrNull() == chosen.id
                Log.i("AudioLive", "route device=${LiveAudioRoute.name(chosen.type)} reason=$reason applied=$applied")
                if(applied) { applying = null; if(announce) announce(chosen, reason) }
                else applying = Selection(chosen, before, reason, announce)
                return
            }
            Log.w("AudioLive", "route select refused device=${LiveAudioRoute.name(chosen.type)} reason=$reason")
            skipped += chosen.id
            devices = runCatching { manager.availableCommunicationDevices }.getOrElse { devices }
        }
        routeUnavailable(reason)
    }

    private companion object { const val MAX_ROUTE_ATTEMPTS = 3 }

    private fun routeUnavailable(reason: String) {
        Log.w("AudioLive", "route unavailable reason=$reason")
        failure.compareAndSet(null, "AUDIO_ROUTE_UNAVAILABLE")
    }

    private fun announce(device: LiveAudioRoute.Device, reason: String) {
        pendingRoute.set(LiveAudioEvent.Route(LiveAudioRoute.name(device.type), reason))
    }

    /** Starts the prepared recorder once the provider is ready. */
    fun startCapture() {
        if(!prepared) prepare()
        val capture = recorder ?: return
        val track = player ?: return
        lock.withLock {
            if(!allowed()) return
            capture.startRecording()
            if(capture.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw AudioFailure("CAPTURE_FAILED", "Microphone did not start")
        }
        if(!allowed()) { stopNow(); return }
        voicedFrames = 0; quietFrames = 0; noiseRms = 100.0
        resumeClock()
        Log.i("AudioLive", "captureReady monotonicMs=$lastCapture source=VOICE_COMMUNICATION rate=16000 aec=${echo?.enabled} captureBufferFrames=${capture.bufferSizeInFrames} outputBufferFrames=${track.bufferSizeInFrames} outputRate=$outputRate playbackBoundMs=8000 uploadBoundBytes=48000")
    }

    /** Restarts the capture stall clock after the worker intentionally paused capture (reconnect). */
    fun resumeClock() {
        lastCapture = SystemClock.elapsedRealtime(); lastHealthCheck = lastCapture
    }

    fun resetVoice() { voicedFrames = 0; quietFrames = 0 }

    fun capture() {
        val capture = recorder ?: return
        pendingRoute.getAndSet(null)?.let { route ->
            // A different microphone has a different noise floor.
            voicedFrames = 0; quietFrames = 0; noiseRms = 100.0
            listener.emit(route)
        }
        val now = SystemClock.elapsedRealtime()
        if(now - lastCapture > 250) throw AudioFailure("QUEUE_BACKLOG", "Live capture processing stalled")
        lastCapture = now
        if(now - lastHealthCheck >= 1000) {
            lastHealthCheck = now
            if(capture.activeRecordingConfiguration?.isClientSilenced == true) throw AudioFailure("CAPTURE_SILENCED", "Microphone capture was silenced")
            if(echo?.enabled != true) throw AudioFailure("AEC_UNAVAILABLE", "Echo cancellation stopped")
        }
        repeat(5) {
            if(!allowed()) return
            val count = lock.withLock {
                if(!allowed()) return
                capture.read(captureBuffer, 0, captureBuffer.size, AudioRecord.READ_NON_BLOCKING)
            }
            if(!allowed()) { stopNow(); return }
            if(count < 0) throw AudioFailure("CAPTURE_FAILED", "Live microphone capture failed")
            if(count == 0) return
            capturedFrames += count / 2
            detectSpeech(captureBuffer, count)
            if(allowed() && listener.upload(captureBuffer, count)) uploadedFrames += count / 2
        }
    }

    private fun detectSpeech(bytes: ByteArray, count: Int) {
        val frames = count / 2
        if(frames == 0) return
        var sum = 0.0; var crossings = 0; var previous = 0
        for(i in 0 until frames) {
            val sample = ((bytes[i * 2].toInt() and 255) or (bytes[i * 2 + 1].toInt() shl 8)).toShort().toInt()
            sum += sample.toDouble() * sample
            if(i > 0 && (sample >= 0) != (previous >= 0)) crossings++
            previous = sample
        }
        val rms = sqrt(sum / frames)
        meterFrames += frames; meterSquares += sum
        if(meterFrames >= 1600) {
            val level = ((20 * log10(maxOf(sqrt(meterSquares / meterFrames), 1.0) / 32768) + 60) / 60).toFloat().coerceIn(0f, 1f)
            if(allowed()) listener.level(level, meterFrames)
            meterFrames = 0; meterSquares = 0.0
        }
        val crossingRate = crossings.toDouble() / frames
        val voice = rms > maxOf(450.0, noiseRms * 3.5) && crossingRate in 0.015..0.40
        if(voice) { voicedFrames += frames; quietFrames = 0 }
        else {
            voicedFrames = 0; quietFrames += frames
            if(!speaking) noiseRms = noiseRms * 0.98 + minOf(rms, 1000.0) * 0.02
        }
        if(!speaking && voicedFrames >= 1920) listener.localSpeechStarted()
        else if(speaking && quietFrames >= 9600 && listener.localSpeechMayEnd()) setSpeech(false)
    }

    fun setSpeech(active: Boolean) {
        if(speaking == active) return
        speaking = active
        listener.emit(LiveAudioEvent.Speech(active))
        listener.speechChanged(active)
    }

    fun enqueue(turn: LiveOutputTurn, bytes: ByteArray, ack: PlaybackChunkAck? = null) {
        if(bytes.size % 2 != 0) throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live PCM is not aligned")
        val track = player ?: throw AudioFailure("PLAYBACK_FAILED", "Live output is unavailable")
        val pending = queuedBytes + (writtenFrames - playedFrames(track)).coerceAtLeast(0) * 2
        if(pending + bytes.size > outputRate * 2 * 8) throw AudioFailure("QUEUE_BACKLOG", "Live playback exceeds eight seconds")
        if(bytes.isNotEmpty()) {
            queuedBytes += bytes.size; turn.pendingBytes += bytes.size
            pcm.addLast(PcmChunk(turn, bytes, ack))
        } else if(ack != null) {
            // An empty chunk has nothing left to play once everything before it has played.
            inFlightChunks.addLast(InFlightChunk(turn, ack, writtenFrames + pcm.sumOf { (it.bytes.size - it.offset) / 2L }))
        }
    }

    private fun playedFrames(track: AudioTrack): Long = track.playbackHeadPosition.toLong() and 0xffffffffL

    fun play() {
        if(!allowed()) return
        val track = player ?: return
        val chunk = pcm.peekFirst()
        if(chunk != null) {
            val count = lock.withLock {
                if(!allowed()) return
                if(track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                track.write(chunk.bytes, chunk.offset, chunk.bytes.size - chunk.offset, AudioTrack.WRITE_NON_BLOCKING)
            }
            if(!allowed()) { stopNow(); return }
            if(count < 0) throw AudioFailure("PLAYBACK_FAILED", "Live playback write failed")
            if(count > 0) {
                if(chunk.turn.startFrame < 0) chunk.turn.startFrame = writtenFrames
                writtenFrames += count / 2
                playbackFrames += count / 2
                queuedBytes -= count; chunk.turn.pendingBytes -= count
                chunk.offset += count; chunk.turn.endFrame = writtenFrames
                if(!chunk.turn.speaking) {
                    chunk.turn.speaking = true
                    listener.emit(LiveAudioEvent.Playback(chunk.turn.id, "speaking"))
                    Log.i("AudioLive", "firstTrack monotonicMs=${SystemClock.elapsedRealtime()} responseId=${chunk.turn.id} writtenFrames=$writtenFrames")
                }
                if(chunk.offset == chunk.bytes.size) {
                    pcm.removeFirst()
                    chunk.ack?.let { inFlightChunks.addLast(InFlightChunk(chunk.turn, it, writtenFrames)) }
                }
            }
        }
        val played = playedFrames(track)
        acknowledge(played)
        while(outputs.isNotEmpty()) {
            val turn = outputs.peekFirst()
            if(!turn.complete || turn.pendingBytes != 0 || played < turn.endFrame) break
            outputs.removeFirst()
            if(!turn.interrupted) {
                if(turn.speaking) {
                    listener.emit(LiveAudioEvent.Playback(turn.id, "stopped"))
                    listener.turnPlayed(turn)
                } else listener.emit(LiveAudioEvent.ResponseDone(turn.id, turn.inputId ?: ""))
                if(turn.final) listener.remember(turn)
            }
        }
        val pending = queuedBytes + (writtenFrames - played).coerceAtLeast(0) * 2
        val now = SystemClock.elapsedRealtime()
        if(pending > outputRate * 2 * 4) {
            if(backlogSince == 0L) backlogSince = now
            if(now - backlogSince > 5000) throw AudioFailure("QUEUE_BACKLOG", "Live playback backlog persists")
        } else backlogSince = 0
    }

    /** Reports chunks whose last frame has played, oldest first. */
    private fun acknowledge(played: Long) {
        while(inFlightChunks.isNotEmpty() && played >= inFlightChunks.peekFirst().endFrame) {
            val chunk = inFlightChunks.removeFirst()
            chunk.turn.ackedFrame = chunk.endFrame
            listener.chunkPlayed(chunk.ack)
        }
    }

    /**
     * Drops queued audio; only turns that were audibly speaking report the [state]. Chunks that had
     * fully played are acknowledged first; the return value is how many milliseconds of the audible
     * turn's unfinished head chunk were heard (0 if it had not started).
     */
    fun stopPlayback(state: String, current: LiveOutputTurn?): Long {
        val track = player
        val played = track?.let { lock.withLock { runCatching { it.pause() }; playedFrames(it) } } ?: 0L
        acknowledge(played)
        if(outputs.isNotEmpty()) Log.i("AudioLive", "playbackStop monotonicMs=${SystemClock.elapsedRealtime()} state=$state playedFrames=$played queuedBytes=$queuedBytes")
        val audible = outputs.firstOrNull { it.speaking && !it.interrupted } ?: current
        val playedMs = playedMs(audible, played)
        if(track != null) lock.withLock { track.pause(); track.flush() }
        pcm.clear(); inFlightChunks.clear(); queuedBytes = 0; writtenFrames = 0; backlogSince = 0
        for(turn in outputs) {
            turn.pendingBytes = 0; turn.endFrame = 0
            if(!turn.interrupted) {
                turn.interrupted = true
                if(turn.speaking) listener.emit(LiveAudioEvent.Playback(turn.id, state))
            }
        }
        current?.interrupted = true
        outputs.clear()
        return playedMs
    }

    private fun playedMs(turn: LiveOutputTurn?, played: Long): Long {
        if(turn == null || turn.startFrame < 0) return 0L
        val head = maxOf(turn.startFrame, turn.ackedFrame)
        val heard = (played - head).coerceIn(0L, (turn.endFrame - head).coerceAtLeast(0L))
        return heard * 1000L / outputRate
    }

    fun clear() { pcm.clear(); inFlightChunks.clear(); outputs.clear(); queuedBytes = 0 }

    fun release(): Boolean = lock.withLock {
        var restored = true
        recorder?.let { capture ->
            runCatching { capture.stop() }
            if(runCatching { capture.release() }.isFailure) restored = false
        }
        recorder = null
        echo?.let { if(runCatching { it.release() }.isFailure) restored = false }; echo = null
        player?.let { track ->
            runCatching { track.pause(); track.flush() }
            if(runCatching { track.release() }.isFailure) restored = false
        }
        player = null
        routeDevice = 0
        if(deviceListenerAdded) {
            if(runCatching { manager.removeOnCommunicationDeviceChangedListener(deviceListener) }.isFailure) restored = false
            deviceListenerAdded = false
        }
        if(deviceCallbackAdded) {
            if(runCatching { manager.unregisterAudioDeviceCallback(deviceCallback) }.isFailure) restored = false
            deviceCallbackAdded = false
        }
        pendingRoute.set(null); applying = null
        if(routeOwned) {
            if(runCatching {
                // A device unplugged during the session cannot be restored; give the route back to the platform.
                val previous = oldDevice?.takeIf { old -> manager.availableCommunicationDevices.any { it.id == old.id } }
                if(previous == null || !manager.setCommunicationDevice(previous)) {
                    val gone = previous != null && manager.availableCommunicationDevices.none { it.id == previous.id }
                    if(previous != null && !gone) restored = false
                    manager.clearCommunicationDevice()
                }
                manager.mode = oldMode
            }.isFailure) restored = false
            routeOwned = false
        }
        if(focusOwned) {
            if(runCatching { manager.abandonAudioFocusRequest(focus) }.isFailure) restored = false
            focusOwned = false
        }
        restored
    }
}
