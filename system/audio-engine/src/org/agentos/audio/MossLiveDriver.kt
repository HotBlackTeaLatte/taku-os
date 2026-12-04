// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.os.SystemClock
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * MOSS-Live full-duplex driver. One lease and one worker own capture, playback and the provider
 * conversation. Barge-in is server driven: local voice activity never stops playback; the provider's
 * `response.audio.stop` does, and the driver answers with `playback.stopped`. Every chunk and turn
 * that actually played is acknowledged so the provider's context matches what the user heard.
 */
internal class MossLiveDriver(private val context: Context, request: AudioRequest, initialWakeCapture: StandbyVadEngine? = null,
    /** The engine-wide client (see [LiveConnectHttp.sharedClient]); this driver never shuts it down. */
    private val client: OkHttpClient = LiveConnectHttp.sharedClient()) : AudioDriver {
    private sealed interface Work {
        data class Open(val generation: Long, val socket: WebSocket) : Work
        data class Message(val generation: Long, val json: String) : Work
        data class Binary(val generation: Long, val bytes: ByteArray) : Work
        data class Command(val generation: Long, val command: LiveAudioCommand) : Work
        data object MuteChanged : Work
        class Video(val generation: Long, val source: String, val monotonicUs: Long, val keyFrame: Boolean, val data: ByteArray) : Work
        data class VideoStarted(val generation: Long, val source: String) : Work
        data class VideoMasked(val generation: Long, val source: String, val masked: Boolean, val reason: String) : Work
        data class VideoStopped(val generation: Long, val source: String, val reason: String) : Work
        class Wake(val reason: String, val preroll: ByteArray? = null) : Work
        data class StandbyPaused(val reason: String?) : Work
        /** A dwell detector callback, applied on the worker. */
        class Dwell(val generation: Long, val kind: String, val seq: Long, val hash: String = "", val dwellMs: Int = 0, val reason: String = "") : Work
    }
    private enum class Handshake { Attaching, Mode, Configuring, Updating, Ready }
    private data class InputTurn(val id: String, val text: StringBuilder = StringBuilder(), var final: Boolean = false)
    private data class ToolCall(val id: String, val itemId: String, val action: String, val text: String, val args: String,
        val result: AtomicReference<String?> = AtomicReference(null), var delivered: Boolean = false, var sent: Boolean = false,
        /** A Live control receipt (standby): its confirmation asks for no spoken reply. */
        var control: Boolean = false)
    private class MossTurn(id: String, inputId: String?, val runId: String, val turnId: String) : LiveOutputTurn(id, inputId) {
        var played = false
        var stopReported = false
    }

    private val stopped = AtomicBoolean()
    private val finishing = AtomicBoolean()
    private val muted = AtomicBoolean(request.muted)
    private val generation = AtomicLong()
    private val failure = AtomicReference<String?>()
    /** A socket of connection generation `first` reported a retryable loss (`second`); the worker feeds it to [link]. */
    private val lost = AtomicReference<Pair<Long, String>?>()
    /** Provider connection state; see [LiveLink]. Worker only. */
    private var link: LiveLink.State = LiveLink.initial(request.muted)
    private val incomingBytes = AtomicInteger()
    private val work = ArrayBlockingQueue<Work>(256)
    private val calls = ConcurrentHashMap<String, ToolCall>()
    /** Every call id this connection has seen; `response.done` repeats calls that may already be answered. */
    private val seenCalls = LinkedHashSet<String>()
    /** The connect attempt in progress (openConnection until ready or failure), or null once connected. */
    private var timing: ConnectTimingTracker? = null
    /** The last completed connect, completed later by the first shared video keyframe. */
    private var connectedTiming: ConnectTimingTracker? = null
    private val backpressure = MossBackpressure()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var credential: EngineConfig.Control? = null
    /** Written only by the worker; read by [live] to reject commands before the provider is ready. */
    @Volatile private var connected = false
    private var io: LiveAudioIo? = null
    private var outputRate = 48000
    private var worker: Thread? = null
    private lateinit var sink: AudioDriver.Sink
    private var announced = false
    private var handshake = Handshake.Attaching
    /** Provider session kept across mute, reconnect and network loss so the conversation resumes. */
    private var providerSession: String? = null
    private var attachRequested: String? = null
    private var connectionGeneration = 0L
    private var connectDeadline = 0L
    private var inputCounter = 0L
    private var input: InputTurn? = null
    private var output: MossTurn? = null
    private val turns = HashMap<String, MossTurn>()
    private var audioContext: PlaybackChunkAck? = null
    private val history = ArrayDeque<LiveHistoryTurn>(request.history)
    private var historyChars = request.history.sumOf { it.text.length }
    /** Codec the provider negotiated for this connection, or null for audio only. */
    @Volatile private var videoCodec: String? = null
    /** The source the user asked for; it stays wanted while privacy masking withholds it. */
    @Volatile private var videoWanted = "none"
    /** The source chosen earlier in this conversation, restored on a replacement connection; null applies the default. */
    private val initialVideo = request.video?.takeIf { it in MossWireProtocol.VIDEO_SOURCES }
    private var initialVideoApplied = false
    private var videoSending = false
    private var videoMasked = false
    private var videoProtectedMasked = false
    private var awaitingKey = true
    private var privacyCheckedAt = 0L
    private var handshakeSentAt = 0L
    private var lastPingSentAt = 0L
    private val pings = MossPingClock()
    private var lastRttMs: Int? = null
    /** Maps encoder timestamps onto the 16 kHz microphone sample clock the provider aligns video with. */
    @Volatile private var clockSamples = 0L
    @Volatile private var clockUs = 0L
    private var videoCreated = false
    private val video by lazy { videoCreated = true; LiveVideoIo(context, object : LiveVideoIo.Listener {
        override fun started(source: String) { work.offer(Work.VideoStarted(generation.get(), source)) }
        override fun frame(source: String, monotonicUs: Long, keyFrame: Boolean, data: ByteArray) {
            // A full queue drops the frame; video never fails the voice session.
            work.offer(Work.Video(generation.get(), source, monotonicUs, keyFrame, data))
        }
        override fun masked(source: String, masked: Boolean, reason: String) {
            work.offer(Work.VideoMasked(generation.get(), source, masked, reason))
        }
        override fun stopped(source: String, reason: String) { work.offer(Work.VideoStopped(generation.get(), source, reason)) }
    }) }
    /** `active`, `hot_standby` (connected, video paused) or `cold_standby` (disconnected, listening on the phone). */
    @Volatile private var standbyState = LiveStandbyPolicy.ACTIVE
    private var lastActivity = SystemClock.elapsedRealtime()
    private var standbyCheckedAt = 0L
    private var batteryCheckedAt = 0L
    private var standbyVad: StandbyVadEngine? = initialWakeCapture
    private var newWakeHandoff = initialWakeCapture != null
    /** Speech that woke cold standby, replayed to the provider before live capture. */
    private var preroll: ByteArray? = null
    /** Video paused by hot standby (not by privacy masking); resumes when the conversation does. */
    private var videoStandby = false
    /** The passive listener failed once in this lease; cold standby is not tried again. */
    private var coldUnavailable = false
    /** A model-requested cold standby waiting for its receipt to be confirmed before the connection closes. */
    private var pendingColdCall: String? = null
    private var pendingColdDeadline = 0L
    /** The last confirmed user input; a tool call after its reply ended still belongs to it. */
    private var lastFinalInput: InputTurn? = null
    /**
     * An unprompted screen remark is in flight. A tool call before the user really answers it came from
     * the screen, not the user: with no user input it is refused at once as a control receipt (no
     * response.create, so no loop); a call owned by an input still being transcribed is held until a
     * non-empty final transcript lifts the fence, and refused if the speech ends without one.
     */
    private var proactiveToolFence = false
    /** The next reply comes from a ProactiveSpeak: its audio is not the user's activity. */
    private var proactiveTurn = false
    private var fenceDeadline = 0L
    /** Last time the shared screen changed; extends active Live (not the user's activity) for at most [VISUAL_HOLD_MAX_MS]. */
    private var lastVisualMotion = 0L
    /** Only the user's own speech, text or actions; a proactive remark never moves it. Caps the visual hold. */
    private var lastUserActivity = SystemClock.elapsedRealtime()
    private var visualBatteryOk = true
    private var visualBatteryCheckedAt = 0L
    private var pushedProactive: LiveProactiveConfig? = null
    /** Why the engine cannot watch the screen (e.g. NO_CAPTURE_VIDEO_OUTPUT), or "" when it can. */
    private var proactiveUnavailable = ""
    private var dwellThread: android.os.HandlerThread? = null
    private var dwell: LiveScreenDwellDetector? = null
    private val audioManager by lazy { context.getSystemService(android.media.AudioManager::class.java) }
    private val keyguard by lazy { context.getSystemService(android.app.KeyguardManager::class.java) }
    private val power by lazy { context.getSystemService(android.os.PowerManager::class.java) }

    private val listener = object : LiveAudioIo.Listener {
        override fun emit(event: LiveAudioEvent) = this@MossLiveDriver.emit(event)
        override fun level(level: Float, frames: Int) = sink.level(level, frames)
        override fun upload(bytes: ByteArray, count: Int): Boolean {
            val sent = sendBinary(MossWireProtocol.encodeAudio(bytes, count))
            if(sent) { clockSamples = (io?.uploadedFrames ?: 0L) + count / 2; clockUs = System.nanoTime() / 1000 }
            return sent
        }
        /** The provider decides barge-in; local detection only drives levels and UI hints. */
        override fun localSpeechStarted() = Unit
        override fun localSpeechMayEnd(): Boolean = false
        override fun speechChanged(active: Boolean) { if(!active) deliverTools() }
        override fun remember(turn: LiveOutputTurn) = this@MossLiveDriver.remember("model", turn.text.toString())
        override fun chunkPlayed(ack: PlaybackChunkAck) {
            if(ack.runId.isNotBlank() && ack.turnId.isNotBlank() && ack.chunkId.isNotBlank())
                send(MossWireProtocol.playbackChunkCompleted(ack))
        }
        override fun turnPlayed(turn: LiveOutputTurn) {
            val moss = turn as? MossTurn ?: return
            moss.played = true
            if(moss.runId.isNotBlank() && moss.turnId.isNotBlank()) send(MossWireProtocol.playbackCompleted(moss.runId, moss.turnId))
            turns.remove(key(moss.runId, moss.turnId))
            if(output === moss) output = null
        }
    }

    override fun start(sink: AudioDriver.Sink) {
        this.sink = sink
        worker = Thread({ run() }, "audio-moss-live").also { it.start() }
    }

    override fun live(command: LiveAudioCommand) {
        if(stopped.get()) throw AudioFailure("INPUT_CLOSED", "The live session has closed")
        if(command is LiveAudioCommand.Mute) {
            if(muted.getAndSet(command.muted) == command.muted) return
            generation.incrementAndGet()
            socket?.cancel()
            io?.stopNow()
            offer(Work.MuteChanged)
            return
        }
        if(muted.get()) throw AudioFailure("MIC_MUTED", "Resume Live Talk before sending input")
        if(command is LiveAudioCommand.SetStandby) {
            command.callId?.let { id ->
                // The driver answers this call itself; nobody else may answer it differently.
                val call = calls[id] ?: throw AudioFailure("SESSION_CHANGED", "The provider tool call is no longer active")
                if(!call.result.compareAndSet(null, CONTROL_RECEIPT)) throw AudioFailure("REQUEST_CONFLICT", "Tool result already accepted")
            }
            offer(Work.Command(generation.get(), command)); return
        }
        if(standbyState == LiveStandbyPolicy.COLD) {
            // Silent context must never wake cold standby; it is dropped and the next connection gets fresh state.
            if(command is LiveAudioCommand.ContextNote) return
            // An unprompted remark never wakes standby.
            if(command is LiveAudioCommand.ProactiveSpeak) throw AudioFailure("LIVE_STANDBY", "Live Talk is in standby")
            // A task result or typed text wakes it; the caller retries once connected.
            offer(Work.Wake("task_event"))
            throw AudioFailure("LIVE_CONNECTING", "Live Talk is waking up")
        }
        if(!connected) throw AudioFailure("LIVE_CONNECTING", "Wait for Live Talk to connect")
        if(command is LiveAudioCommand.SetVideo && command.source != "none") {
            if(videoCodec == null) throw AudioFailure("VIDEO_UNSUPPORTED", "The provider did not accept a video stream for this connection")
            if(deviceLocked()) throw AudioFailure("DEVICE_LOCKED", "Unlock the device before sharing the screen or camera")
        }
        if(command is LiveAudioCommand.ToolResult) {
            val call = calls[command.callId] ?: throw AudioFailure("SESSION_CHANGED", "The provider tool call is no longer active")
            val prior = call.result.get()
            if(prior != null) {
                if(prior != command.result) throw AudioFailure("REQUEST_CONFLICT", "Tool result differs from the accepted result")
                return
            }
            if(!call.result.compareAndSet(null, command.result)) throw AudioFailure("REQUEST_CONFLICT", "Tool result already accepted")
        }
        offer(Work.Command(generation.get(), command))
    }

    override fun finish() { finishing.set(true); close() }
    override fun close() {
        if(!stopped.compareAndSet(false, true)) return
        generation.incrementAndGet()
        credential?.close()
        socket?.cancel()
        io?.stopNow()
        worker?.interrupt()
    }

    private fun captureAllowed(): Boolean = !muted.get() && !stopped.get() && connectionGeneration == generation.get()

    private fun offer(item: Work) {
        if(!work.offer(item)) failure.compareAndSet(null, "QUEUE_BACKLOG")
    }

    private fun run() {
        var restored = true
        try {
            if(muted.get()) {
                announced = true
                sink.ready()
                sink.live(LiveAudioEvent.Mic(true))
            } else openConnection()
            while(!stopped.get()) {
                failure.get()?.let { throw AudioFailure(it, "Live Talk did not complete") }
                iterate()
            }
        } catch(_: InterruptedException) {
            if(!stopped.get()) sink.failed("CAPTURE_FAILED")
        } catch(error: Exception) {
            val code = (error as? AudioFailure)?.code ?: "AUDIO_UNAVAILABLE"
            Log.w("AudioLive", "provider=moss-live failure=$code detail=${if(error is AudioFailure) error.message else error.javaClass.simpleName}")
            if(!stopped.get()) {
                connectFailed(code)
                sink.failed(code)
            }
        } finally {
            stopped.set(true)
            connected = false
            generation.incrementAndGet()
            credential?.close()
            socket?.close(1000, null); socket?.cancel(); socket = null
            io?.let { restored = it.release() && restored; it.clear() }
            standbyVad?.stop(); standbyVad = null; preroll=null
            if(videoCreated) video.release()
            dwell?.stop(); dwellThread?.quitSafely(); dwellThread = null
            screenShared = false
            work.clear(); calls.clear(); history.clear(); turns.clear()
            // The HTTP client is shared by the engine: its pool and TLS sessions outlive this lease.
            Log.i("AudioLive", "released provider=moss-live monotonicMs=${SystemClock.elapsedRealtime()} capturedFrames=${io?.capturedFrames ?: 0} uploadedFrames=${io?.uploadedFrames ?: 0} playbackFrames=${io?.playbackFrames ?: 0} restored=$restored")
            if(finishing.get()) sink.completed()
            sink.released(restored)
        }
    }

    /** One worker turn. A lost connection is retried inside the driver; anything else, or a retry that ran out, ends the session. */
    private fun iterate() {
        try { step() } catch(error: AudioFailure) {
            if(error.code !in LiveLink.TRANSIENT || stopped.get() || link is LiveLink.State.Ended) throw error
            connectionLost(error.code)
        }
    }

    private fun step() {
        lost.getAndSet(null)?.let { (owner, code) -> if(owner == connectionGeneration) connectionLost(code) }
        val item = work.poll(10, TimeUnit.MILLISECONDS)
        if(item != null) handle(item)
        if(stopped.get()) return
        if(!connected && connectDeadline != 0L && SystemClock.elapsedRealtime() >= connectDeadline)
            throw AudioFailure("CONNECT_TIMEOUT", "Live Talk did not become ready")
        if(connected && !muted.get() && connectionGeneration == generation.get()) {
            io?.capture()
            io?.play()
            val now = SystemClock.elapsedRealtime()
            if(now - privacyCheckedAt >= PRIVACY_CHECK_MS) { privacyCheckedAt = now; checkPrivacy() }
            if(standbyState == LiveStandbyPolicy.ACTIVE && now - lastPingSentAt >= PING_INTERVAL_MS) {
                lastPingSentAt = now
                if(runCatching { send(MossWireProtocol.ping(now)) }.getOrDefault(false)) pings.sent(now)
            }
        }
        val now = SystemClock.elapsedRealtime()
        if(link is LiveLink.State.Rotating || link is LiveLink.State.Retrying) link(LiveLink.Input.Tick(now, quietForReconnect()))
        if(pendingColdCall != null && now >= pendingColdDeadline) applyPendingCold()
        if(fenceDeadline != 0L && now >= fenceDeadline) refuseFencedCalls()
        if(connected && LiveProactivePolicy.current !== pushedProactive) pushProactiveConfig()
        if(!muted.get() && now - standbyCheckedAt >= STANDBY_CHECK_MS) { standbyCheckedAt = now; checkStandby(now) }
    }

    /** Feeds [input] to the connection state machine and carries out what it decides. */
    private fun link(input: LiveLink.Input) {
        val (next, effects) = LiveLink.reduce(link, input)
        if(next != link) Log.i("AudioLive", "provider=moss-live link=$next")
        link = next
        for(effect in effects) when(effect) {
            is LiveLink.Effect.Reconnecting -> {
                dropConnection()
                if(!stopped.get()) sink.live(LiveAudioEvent.Connection("reconnecting", lastRttMs))
            }
            is LiveLink.Effect.Reconnect -> { dropConnection(); openConnection() }
            is LiveLink.Effect.GoCold -> {
                dropConnection()
                // A wake capture still held from a failed wake is replaced by a fresh listener.
                standbyVad?.stop(); standbyVad = null; preroll = null; newWakeHandoff = false
                if(standbyState == LiveStandbyPolicy.ACTIVE) enterHot(effect.reason)
                enterCold(effect.reason)
            }
            is LiveLink.Effect.End -> throw AudioFailure(effect.code, "Live Talk could not stay connected")
        }
    }

    private fun connectionLost(code: String) {
        Log.w("AudioLive", "provider=moss-live connectionLost code=$code link=$link")
        link(LiveLink.Input.Lost(code, SystemClock.elapsedRealtime(), LiveStandbyPolicy.current.enabled && coldAvailable()))
    }

    /** Nobody is speaking or being answered: a provider rotation can switch connections unnoticed. */
    private fun quietForReconnect(): Boolean {
        val audio = io ?: return true
        return !audio.speaking && output == null && audio.outputs.isEmpty() && pendingColdCall == null &&
            input.let { it == null || it.final || it.text.isEmpty() } && calls.values.none { it.result.get() == null }
    }

    /**
     * Retires the current provider connection while the audio route, the echo canceller and the
     * foreground service stay up. What belonged to that connection (unanswered calls, an unfinished
     * turn, playback) is dropped; the provider session and the confirmed history stay so the next
     * connection resumes the conversation. Video pauses and resumes once connected again.
     */
    private fun dropConnection() {
        val wasConnected = connected
        connected = false; connectDeadline = 0
        // Not connected, so this sends nothing; Live Talk still learns the video paused.
        if(videoSending) { stopVideo("RECONNECTING", masked = true); videoStandby = true }
        // Retire the connection before anything that could reach it: from here send()/sendBinary()
        // return false instead of throwing, so playback ACKs below can never cut this cleanup short,
        // and the old socket's own failure callback is ignored.
        generation.incrementAndGet()
        // Calls next: ending speech below delivers held calls, and none may go to a retiring connection.
        calls.clear(); seenCalls.clear(); input = null; lastFinalInput = null; pendingColdCall = null
        proactiveToolFence = false; proactiveTurn = false; fenceDeadline = 0L; pushedProactive = null
        if(wasConnected) io?.let { audio -> audio.stopPlayback("interrupted", output); audio.setSpeech(false) }
        output = null; audioContext = null; turns.clear()
        handshake = Handshake.Attaching
        backpressure.resetVideo()
        socket?.cancel(); socket = null
    }

    /** [resumeRejected] reopens inside the same connect attempt after the provider refused the saved session. */
    private fun openConnection(resumeRejected: Boolean = false) {
        if(stopped.get() || muted.get()) return
        backpressure.resetVideo()
        pings.reset()
        connected = false
        handshake = Handshake.Attaching
        connectionGeneration = generation.incrementAndGet()
        val current = connectionGeneration
        connectDeadline = SystemClock.elapsedRealtime() + 20000
        val tracker = timing?.takeIf { resumeRejected }?.retry() ?: ConnectTimingTracker().also { it.mark("start") }
        timing = tracker
        if(!stopped.get()) sink.live(LiveAudioEvent.Connection(if(link is LiveLink.State.Reconnecting) "reconnecting" else "connecting"))
        val operation = EngineConfig.Control(JSONObject().put("op", "mossCredential"))
        credential = operation
        tracker.mark("credentialStart")
        val key = try { operation.use { it.execute().getString("key") } } finally { credential = null }
        tracker.mark("credentialEnd")
        if(stopped.get() || current != generation.get()) return
        // The tag routes this call's DNS/TCP/TLS/upgrade events to this attempt's tracker only.
        val request = Request.Builder().url(MossWireProtocol.ENDPOINT).header("Authorization", "Bearer $key")
            .tag(ConnectTimingTracker::class.java, tracker).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if(stopped.get() || current != generation.get()) webSocket.cancel()
                else offer(Work.Open(current, webSocket))
            }
            override fun onMessage(webSocket: WebSocket, text: String) = receive(current, text.length) { Work.Message(current, text) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = receive(current, bytes.size) { Work.Binary(current, bytes.toByteArray()) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val status = response?.code ?: 0
                val body = runCatching { response?.body?.string()?.take(4096) }.getOrNull()
                val code = MossWireProtocol.classifyHttpError(status, body)
                Log.w("AudioLive", "provider=moss-live wsFailure http=$status code=$code err=${t.javaClass.simpleName}")
                socketEnded(current, code)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                socketEnded(current, when(code) { 1008 -> "PROVIDER_REJECTED"; 1013 -> "PROVIDER_RATE_LIMITED"; else -> "NETWORK_FAILED" })
            }
        })
        // OkHttp runs DNS/TCP/TLS/upgrade on its dispatcher; this worker is idle until the socket opens,
        // so it prepares the audio route meanwhile. Not while a wake capture still owns the microphone,
        // and a rejected-resume reconnect reuses what is already prepared.
        if(!muted.get() && standbyVad == null && !newWakeHandoff && io == null && !stopped.get() && current == generation.get()) {
            val audio = LiveAudioIo(context, failure, stopped, ::captureAllowed, listener, outputRate).also { io = it }
            prepareAudio(audio, tracker)
            tracker.put("audioParallel", true)
        }
    }

    /** Called on the OkHttp thread: a retryable loss goes to the worker's state machine, the rest ends the session. */
    private fun socketEnded(owner: Long, code: String) {
        if(stopped.get() || owner != generation.get()) return
        if(code in LiveLink.TRANSIENT) lost.compareAndSet(null, owner to code) else failure.compareAndSet(null, code)
    }

    private fun prepareAudio(audio: LiveAudioIo, tracker: ConnectTimingTracker?) {
        val began = SystemClock.elapsedRealtime()
        audio.prepare()
        tracker?.put("audioPrepareMs", SystemClock.elapsedRealtime() - began)
        audio.routeMs?.let { tracker?.put("routeMs", it) }
        audio.recordAecMs?.let { tracker?.put("recordAecMs", it) }
        audio.trackMs?.let { tracker?.put("trackMs", it) }
    }

    /** Publishes a failed connect's breakdown (status keeps it after Closed) and logs it once. */
    private fun connectFailed(code: String) {
        val tracker = timing ?: return
        timing = null
        tracker.put("ok", false); tracker.put("failure", code); tracker.mark("failed")
        Log.i("AudioLive", "connectTiming provider=moss-live ${tracker.line()}")
        sink.live(LiveAudioEvent.Connection("failed", lastRttMs, timings = tracker.snapshot()))
    }

    private fun receive(current: Long, size: Int, item: () -> Work) {
        if(stopped.get() || current != generation.get()) return
        if(size > 1_048_576 || incomingBytes.addAndGet(size) > 1_048_576) {
            failure.compareAndSet(null, "QUEUE_BACKLOG")
            return
        }
        if(!work.offer(item())) {
            incomingBytes.addAndGet(-size)
            failure.compareAndSet(null, "QUEUE_BACKLOG")
        }
    }

    private fun handle(item: Work) {
        when(item) {
            is Work.Open -> if(item.generation == generation.get()) {
                socket = item.socket
                attachRequested = providerSession
                handshakeSentAt = SystemClock.elapsedRealtime()
                timing?.mark("attachSent", handshakeSentAt)
                if(!stopped.get()) sink.live(LiveAudioEvent.Connection("handshaking"))
                send(MossWireProtocol.attachSession(providerSession))
            }
            is Work.Message -> {
                incomingBytes.addAndGet(-item.json.length)
                if(item.generation == generation.get()) handleEvent(MossWireProtocol.parse(item.json))
            }
            is Work.Binary -> {
                incomingBytes.addAndGet(-item.bytes.size)
                if(item.generation == generation.get()) handleAudio(item.bytes)
            }
            is Work.Command -> if(item.command is LiveAudioCommand.SetStandby) setStandby(item.command.mode, item.command.callId)
                else if(item.generation == generation.get()) {
                    // Typed text, a task result and a video request are the user's or a task's activity; tool
                    // receipts, silent context and keyframe requests never end standby.
                    if(item.command is LiveAudioCommand.Text || item.command is LiveAudioCommand.Result || item.command is LiveAudioCommand.SetVideo) markActivity()
                    handleCommand(item.command)
                }
            is Work.Wake -> wake(item.reason, item.preroll)
            is Work.StandbyPaused -> if(standbyState == LiveStandbyPolicy.COLD) {
                // A real call or other media keeps the microphone free; a listener failure returns to a live connection.
                // Cold standby bumped the generation, so emit() would drop this; it is still this lease's state.
                if(item.reason == null || item.reason == "CALL" || item.reason == "MEDIA") {
                    if(!stopped.get()) sink.live(LiveAudioEvent.Standby(LiveStandbyPolicy.COLD, item.reason?.lowercase() ?: "listening"))
                } else {
                    // The listener cannot run: stay connected in hot standby for the rest of this lease
                    // instead of reconnecting, failing and reconnecting again.
                    coldUnavailable = true
                    wake("standby_unavailable", null)
                }
            }
            is Work.Video -> if(item.generation == generation.get()) sendVideo(item)
            is Work.VideoStarted -> if(item.generation == generation.get() && item.source == videoWanted && !videoMasked) {
                videoSending = true
                videoProtectedMasked = false
                screenShared = item.source == "screen"
                awaitingKey = true
                send(MossWireProtocol.videoState(item.source, true))
                video.requestKeyframe()
                emit(LiveAudioEvent.Video(item.source, true, masked = false, reason = "", phase = "active"))
                Log.i("AudioLive", "provider=moss-live videoActive source=${item.source}")
                restartDwell()
            }
            is Work.VideoMasked -> if(item.generation == generation.get() && item.source == videoWanted && videoSending) {
                videoProtectedMasked = item.masked
                screenShared = item.source == "screen" && !item.masked
                if(item.masked) {
                    runCatching { send(MossWireProtocol.videoState(item.source, false)) }
                    emit(LiveAudioEvent.Video(item.source, false, masked = true, reason = item.reason, phase = "masked"))
                    dwell?.stop()
                } else {
                    runCatching { send(MossWireProtocol.videoState(item.source, true)) }
                    awaitingKey = true
                    video.requestKeyframe()
                    emit(LiveAudioEvent.Video(item.source, true, masked = false, reason = "", phase = "active"))
                    restartDwell()
                }
            }
            is Work.VideoStopped -> if(item.generation == generation.get() && item.source == videoWanted) {
                stopVideo(item.reason)
            }
            is Work.Dwell -> if(item.generation == generation.get() && connected) dwellEvent(item)
            Work.MuteChanged -> {
                standbyVad?.stop(); standbyVad = null; preroll = null; videoStandby = false; lastFinalInput = null; pendingColdCall = null; backpressure.resetVideo()
                if(standbyState != LiveStandbyPolicy.ACTIVE) { standbyState = LiveStandbyPolicy.ACTIVE; sink.live(LiveAudioEvent.Standby(LiveStandbyPolicy.ACTIVE, "mute")) }
                stopVideo("MIC_MUTED")
                connected = false; connectDeadline = 0
                socket?.close(1000, null); socket?.cancel(); socket = null
                io?.let { audio ->
                    audio.stopPlayback("interrupted", output)
                    audio.setSpeech(false)
                    if(!audio.release()) throw AudioFailure("RESTORE_FAILED", "Live audio route could not be restored")
                    audio.clear()
                }
                io = null
                input = null; output = null; audioContext = null; turns.clear(); calls.clear(); seenCalls.clear()
                proactiveToolFence = false; proactiveTurn = false; fenceDeadline = 0L; pushedProactive = null
                link(if(muted.get()) LiveLink.Input.Mute else LiveLink.Input.Unmute)
                if(muted.get()) {
                    if(!announced) { announced = true; sink.ready() }
                    sink.live(LiveAudioEvent.Mic(true))
                } else openConnection()
            }
        }
    }

    private fun handleEvent(event: MossWireProtocol.Event) {
        when(event) {
            is MossWireProtocol.Event.SessionAttached -> {
                if(handshake != Handshake.Attaching) return
                if(handshakeSentAt > 0L) lastRttMs = (SystemClock.elapsedRealtime() - handshakeSentAt).coerceIn(1L, 60_000L).toInt()
                timing?.mark("attached")
                // A rejected resume yields a fresh session: replay the confirmed conversation as context.
                val resumed = attachRequested != null && event.sessionId == attachRequested
                providerSession = event.sessionId
                handshake = Handshake.Mode
                send(MossWireProtocol.mediaMode())
                handshake = Handshake.Configuring
                timing?.mark("configureSent")
                send(MossWireProtocol.mediaConfigure(48000))
                if(resumed) Log.i("AudioLive", "provider=moss-live resumed session")
            }
            is MossWireProtocol.Event.MediaConfigured -> {
                if(handshake != Handshake.Configuring) return
                if(event.error != null) throw AudioFailure("PROVIDER_REJECTED", "Live provider rejected the audio format")
                outputRate = event.outputSampleRate
                videoCodec = event.videoCodec
                timing?.mark("configured")
                Log.i("AudioLive", "provider=moss-live mediaConfigured rate=$outputRate codec=${videoCodec ?: "none"} playback=${event.playback.ifBlank { "none" }}")
                handshake = Handshake.Updating
                timing?.mark("updateSent")
                send(MossWireProtocol.sessionUpdate(history.toList()))
            }
            is MossWireProtocol.Event.SessionUpdated -> {
                if(handshake != Handshake.Updating) return
                if(event.error != null) throw AudioFailure("PROVIDER_REJECTED", "Live provider rejected the session")
                timing?.mark("updated")
                handshake = Handshake.Ready
                ready()
            }
            is MossWireProtocol.Event.Failure -> {
                if(handshake == Handshake.Attaching && attachRequested != null) {
                    // The saved provider session cannot be resumed; open a fresh one that replays the
                    // confirmed conversation in its instructions.
                    Log.i("AudioLive", "provider=moss-live resume rejected code=${event.code}")
                    providerSession = null; attachRequested = null
                    socket?.cancel(); socket = null
                    openConnection(resumeRejected = true)
                    return
                }
                if(event.code in RECOVERABLE || (connected && event.code in RECOVERABLE_ACTIVE)) {
                    // Provider messages may quote request content; only the code is logged.
                    Log.w("AudioLive", "provider=moss-live recoverable error code=${event.code}")
                    // A reply cut at the 2 s commentary ceiling ends that turn only, never the conversation.
                    if(event.code == "playback_timeout") output?.let { stopTurn(it.runId, it.turnId) }
                    return
                }
                val mapped = MossWireProtocol.classifyServerError(event.code, event.type)
                Log.w("AudioLive", "provider=moss-live serverError code=${event.code} type=${event.type} mapped=$mapped")
                throw AudioFailure(mapped, event.message.ifBlank { "Live provider rejected the session" })
            }
            is MossWireProtocol.Event.Pong -> pings.received(event.clientTimestamp, SystemClock.elapsedRealtime())?.let { rtt ->
                lastRttMs = rtt
                emitConnection("connected")
            }
            is MossWireProtocol.Event.Closing -> {
                Log.i("AudioLive", "provider=moss-live closing code=${event.code} reconnect=${event.reconnect}")
                // The provider retires connections (about every 60 min): switch at the next quiet moment.
                link(LiveLink.Input.ProviderClosing(event.reconnect, SystemClock.elapsedRealtime()))
            }
            else -> if(connected && !muted.get()) conversation(event)
        }
    }

    private fun emitConnection(phase: String, timings: Map<String, Any?>? = null) {
        val queued = socket?.queueSize() ?: 0L
        val quality = MossWireProtocol.connectionQuality(lastRttMs, queued, backpressure.videoPaused)
        emit(LiveAudioEvent.Connection(phase, lastRttMs, quality, queued, timings))
    }

    private fun ready() {
        // Handoff keeps post-keyword speech locally while the socket negotiates. Release before AEC.
        if(deviceLocked() && !LiveStandbyPolicy.current.lockScreenWakeEnabled)throw AudioFailure("DEVICE_LOCKED","Wake disabled while locked")
        standbyVad?.let { capture ->
            val battery=context.getSystemService(android.os.BatteryManager::class.java)
            if(LiveStandbyPolicy.mustEnd(battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY),battery.isCharging,power.isPowerSaveMode))
                throw AudioFailure("BATTERY_LOW","Wake disabled at low battery")
            try {
                preroll=capture.takeWakeAudio()
            } catch(error: AudioFailure) {
                // Only a new wake session requires the entire command. Never send partial PCM.
                if(newWakeHandoff || error.code!="WAKE_CAPTURE_EXPIRED")throw error
                preroll=null
                standbyVad=null
                if(capture.yieldReason()!=null) {
                    // The passive recorder has stopped; do not seize the communication route
                    // during a call/media yield. Resume the existing cold conversation.
                    standbyState=LiveStandbyPolicy.HOT
                    enterCold("wake_audio_dropped")
                    return
                }
                emit(LiveAudioEvent.Standby(LiveStandbyPolicy.ACTIVE,"wake_audio_dropped"))
            }
            standbyVad=null;newWakeHandoff=false
        }
        val tracker = timing
        val waitStart = SystemClock.elapsedRealtime()
        val audio = io ?: LiveAudioIo(context, failure, stopped, ::captureAllowed, listener, outputRate).also { io = it }
        if(!audio.prepared) prepareAudio(audio, tracker)
        // The track was prepared at 48 kHz while the network connected; only a 24 kHz answer rebuilds it.
        audio.reconfigureOutputRate(outputRate)
        val captureStart = SystemClock.elapsedRealtime()
        if(!audio.capturing) audio.startCapture()
        val audioDone = SystemClock.elapsedRealtime()
        tracker?.put("audioWaitMs", audioDone - waitStart)
        tracker?.put("audioIoStartMs", ((tracker.value("audioPrepareMs") as? Long) ?: 0L) + (audioDone - captureStart))
        if(!captureAllowed()) return
        send(MossWireProtocol.micState(true))
        connected = true; connectDeadline = 0
        lastActivity = SystemClock.elapsedRealtime()
        link(LiveLink.Input.Ready(lastActivity))
        lastPingSentAt = lastActivity
        if(runCatching { send(MossWireProtocol.ping(lastActivity)) }.getOrDefault(false)) pings.sent(lastActivity)
        preroll?.let { pcm ->
            // The words that woke cold standby go first, so nothing the user said is lost.
            var offset = 0
            while(offset < pcm.size) { val count = minOf(1280, pcm.size - offset); if(!sendBinary(MossWireProtocol.encodeAudio(pcm.copyOfRange(offset, offset + count), count)))throw AudioFailure("NETWORK_FAILED","Wake audio could not be sent"); offset += count }
            Log.i("AudioLive", "provider=moss-live standby preroll bytes=${pcm.size}")
        }
        preroll = null
        // A replacement connection restores the source chosen earlier in the conversation (none stays off);
        // a new conversation shares the screen by default on system builds with CAPTURE_VIDEO_OUTPUT.
        if(!initialVideoApplied) {
            initialVideoApplied = true
            val codec = videoCodec
            val source = initialVideo ?: if(context.checkSelfPermission(LiveVideoIo.CAPTURE_VIDEO_OUTPUT) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED) "screen" else "none"
            if(videoWanted == "none" && source != "none" && codec != null) {
                videoWanted = source
                if(deviceLocked()) {
                    videoMasked = true
                    emit(LiveAudioEvent.Video(source, false, masked = true, reason = "DEVICE_LOCKED", phase = "masked"))
                } else {
                    startVideo(source, codec)
                }
            }
        }
        // Video paused by standby or a reconnect resumes once the conversation is active again; a
        // reconnect during hot standby stays hot (video paused) until the user speaks.
        if(videoStandby && standbyState == LiveStandbyPolicy.ACTIVE) {
            videoStandby = false
            if(!deviceLocked() && videoWanted != "none") videoCodec?.let { startVideo(videoWanted, it) }
        }
        audio.resumeClock()
        if(!announced) { announced = true; sink.ready() }
        sink.live(LiveAudioEvent.Mic(false))
        // Mic(false) reads as active to Live Talk; a reconnect during hot standby restates the real state.
        if(standbyState == LiveStandbyPolicy.HOT) sink.live(LiveAudioEvent.Standby(LiveStandbyPolicy.HOT, "reconnected"))
        pushProactiveConfig()
        if(tracker != null) {
            timing = null
            tracker.put("ok", true); tracker.mark("ready")
            connectedTiming = tracker
            Log.i("AudioLive", "connectTiming provider=moss-live ${tracker.line()}")
        }
        emitConnection("connected", tracker?.snapshot())
        Log.i("AudioLive", "provider=moss-live ready monotonicMs=${SystemClock.elapsedRealtime()} outputRate=$outputRate")
    }

    private fun conversation(event: MossWireProtocol.Event) {
        val audio = io ?: return
        // Only the user speaking, a new reply or a new tool call ends standby. Tails of a reply and the
        // confirmation of a tool receipt keep the quiet timer fresh but never wake it.
        when(event) {
            is MossWireProtocol.Event.SpeechStarted -> if(event.active) markActivity() else touchActivity()
            is MossWireProtocol.Event.InputTranscript -> markActivity()
            // An unprompted remark's own audio is not the user's activity: it neither wakes standby nor
            // extends the user's activity (the speaking itself still counts as busy).
            is MossWireProtocol.Event.AudioStarted -> if(!proactiveTurn) markActivity()
            // A tool call counts only once it passes deduplication (toolCall); response.done repeats
            // calls already seen and must not wake standby.
            is MossWireProtocol.Event.Ignored, is MossWireProtocol.Event.ItemCreated,
            is MossWireProtocol.Event.ToolCall, is MossWireProtocol.Event.ToolCalls -> Unit
            else -> touchActivity()
        }
        when(event) {
            is MossWireProtocol.Event.SpeechStarted -> {
                Log.i("AudioLive", "provider=moss-live speech active=${event.active}")
                if(event.active && (input?.final != false)) newInput()
                if(event.active) { proactiveTurn = false; fenceDeadline = 0L }
                // Speech after a remark that ends without a real transcript was noise: its held calls are refused shortly.
                else if(proactiveToolFence && input?.final == false) fenceDeadline = SystemClock.elapsedRealtime() + FENCE_GRACE_MS
                audio.setSpeech(event.active)
            }
            is MossWireProtocol.Event.InputTranscript -> {
                if(event.text.isEmpty()) return
                val turn = input?.takeUnless { it.final } ?: newInput()
                turn.text.setLength(0)
                appendText(turn.text, event.text)
                if(event.final) {
                    Log.i("AudioLive", "provider=moss-live inputFinal len=${event.text.length}")
                    finalizeInput()
                } else emit(LiveAudioEvent.Input(turn.id, event.text, false))
            }
            is MossWireProtocol.Event.AudioStarted -> {
                Log.i("AudioLive", "provider=moss-live audioStart hasTurn=${event.turnId.isNotBlank()}")
                turn(event.runId, event.turnId)
            }
            is MossWireProtocol.Event.AudioContext -> {
                // Real MOSS-Live servers may omit turn_id and/or chunk_id (empty string); tolerate
                // missing ids instead of killing the session, and skip chunk-level ack when chunk_id is blank.
                val effectiveRunId = event.runId.ifBlank { output?.runId.orEmpty() }
                if(effectiveRunId.isBlank()) {
                    Log.w("AudioLive", "provider=moss-live ignoring audio context without run_id")
                    return
                }
                val activeTurn = turn(effectiveRunId, event.turnId)
                val effectiveTurnId = event.turnId.ifBlank { activeTurn?.turnId.orEmpty() }
                audioContext = PlaybackChunkAck(effectiveRunId, effectiveTurnId, event.chunkId)
            }
            is MossWireProtocol.Event.OutputTranscript -> {
                val turn = turn(event.runId, event.turnId) ?: return
                if(turn.interrupted) return
                turn.text.setLength(0)
                appendText(turn.text, event.text)
                emit(LiveAudioEvent.Output(turn.id, turn.text.toString(), event.final))
                if(event.final) {
                    Log.i("AudioLive", "provider=moss-live outputFinal len=${event.text.length}")
                    turn.final = true
                    // Playback may already have finished; record the reply the user heard.
                    if(turn.played) remember("model", turn.text.toString())
                }
            }
            is MossWireProtocol.Event.AudioDone -> {
                Log.i("AudioLive", "provider=moss-live audioDone hasTurn=${event.turnId.isNotBlank()}")
                findTurn(event.runId, event.turnId)?.complete = true
            }
            is MossWireProtocol.Event.AudioStop -> {
                Log.i("AudioLive", "provider=moss-live audioStop hasTurn=${event.turnId.isNotBlank()} reason=${event.reason.ifBlank { "none" }}")
                stopTurn(event.runId, event.turnId)
            }
            is MossWireProtocol.Event.Interrupted -> {
                Log.i("AudioLive", "provider=moss-live interrupted hasRun=${event.runId.isNotBlank()} reason=${event.reason.ifBlank { "none" }}")
                if(event.runId.isNotBlank()) stopTurn(event.runId, event.turnId)
                else output?.let { stopTurn(it.runId, it.turnId) }
            }
            is MossWireProtocol.Event.ResponseEnded -> {
                val turn = findTurn(event.runId, event.turnId)
                Log.i("AudioLive", "provider=moss-live responseEnded status=${event.status.ifBlank { "none" }} hadAudio=${turn != null && turn.startFrame >= 0}")
                if(turn != null && turn === output) proactiveTurn = false
                turn?.let {
                    it.complete = true
                    if(it.inputId == input?.id && input?.final == true) input = null
                    if(output === it) output = null
                    // A reply that produced no audio has nothing left to acknowledge.
                    if(it.startFrame < 0 && it.pendingBytes == 0) turns.remove(key(it.runId, it.turnId))
                }
            }
            is MossWireProtocol.Event.ToolCall -> toolCall(event)
            is MossWireProtocol.Event.ToolCalls -> event.calls.forEach(::toolCall)
            is MossWireProtocol.Event.ItemCreated -> calls[event.callId]?.takeIf { it.sent }?.let {
                // A control receipt needs no spoken reply: asking for one would end the standby it confirms.
                if(!it.control) send(MossWireProtocol.responseCreate(it.id))
                calls.remove(it.id)
                // The provider holds this tool output now; Live Talk counts results it carried as reported.
                emit(LiveAudioEvent.ToolDelivered(it.id))
                if(it.id == pendingColdCall) applyPendingCold()
            }
            is MossWireProtocol.Event.Ignored -> Log.i("AudioLive", "provider=moss-live ignored action=${event.action}")
            else -> Unit
        }
    }

    private fun handleAudio(bytes: ByteArray) {
        if(!connected || muted.get()) return
        val audio = io ?: return
        val ack = audioContext
        audioContext = null
        val turn = if(ack != null) findTurn(ack.runId, ack.turnId) ?: turn(ack.runId, ack.turnId) else output
        if(turn == null) {
            Log.w("AudioLive", "provider=moss-live dropping audio frame without active turn bytes=${bytes.size}")
            return
        }
        val pcm = MossWireProtocol.decodeAudio(bytes)
        // A chunk for a reply the user already cut off is acknowledged unplayed by playback.stopped.
        if(turn.interrupted) return
        audio.enqueue(turn, pcm, ack)
    }

    private fun stopTurn(runId: String, turnId: String) {
        val turn = findTurn(runId, turnId) ?: return
        if(turn.stopReported) return
        val playing = io?.outputs?.contains(turn) == true
        val playedMs = if(playing) io?.stopPlayback("interrupted", turn) ?: 0L else 0L
        turn.interrupted = true
        // Flushing playback also drops every later queued reply; each one is reported stopped unheard.
        for(other in turns.values.toList()) if(other === turn || other.interrupted) {
            if(other.stopReported) continue
            other.stopReported = true
            turns.remove(key(other.runId, other.turnId))
            if(output === other) output = null
            if(other.runId.isNotBlank() && other.turnId.isNotBlank()) send(MossWireProtocol.playbackStopped(other.runId, other.turnId, if(other === turn) playedMs else 0L))
        }
    }

    private fun findTurn(runId: String, turnId: String): MossTurn? {
        if(runId.isBlank()) return output
        return turns[key(runId, turnId)] ?: turns.values.firstOrNull { it.runId == runId }
    }

    private fun turn(runId: String, turnId: String): MossTurn? {
        if(runId.isBlank()) return output
        findTurn(runId, turnId)?.let { return it }
        if(turns.size >= 64) throw AudioFailure("QUEUE_BACKLOG", "Live reply history exceeds capacity")
        val turn = MossTurn("m$connectionGeneration-$runId-$turnId", input?.id, runId, turnId)
        turns[key(runId, turnId)] = turn
        output = turn
        io?.outputs?.addLast(turn)
        return turn
    }

    private fun toolCall(event: MossWireProtocol.Event.ToolCall) {
        if(event.callId.isBlank() || event.callId.length > 256 || event.name != MossWireProtocol.TOOL_NAME)
            throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live provider returned an unsupported tool")
        if(!seenCalls.add(event.callId)) return
        if(seenCalls.size > 256) seenCalls.remove(seenCalls.first())
        // Before anything counts as activity: a call during an unprompted remark with no user input is
        // the screen talking, not the user. Refused as a control receipt so no reply or retry follows.
        if(proactiveToolFence && input == null) {
            Log.i("AudioLive", "provider=moss-live toolCall fenced=refused")
            refuseCall(ToolCall(event.callId, "", "", "", "{}"))
            return
        }
        markActivity()
        val args = try { JSONObject(event.arguments.ifBlank { "{}" }) } catch(_: Exception) {
            throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live provider returned invalid tool arguments")
        }
        val action = args.optString("action")
        val text = args.optString("text")
        if(action !in MossWireProtocol.TOOL_ACTIONS || (text.isBlank() && action !in MossWireProtocol.TEXT_OPTIONAL_ACTIONS) || text.length > 12000 ||
            args.has("taskId") && args.optString("taskId").length > 128)
            throw AudioFailure("PROVIDER_PROTOCOL_ERROR", "Live provider returned invalid tool arguments")
        if(calls.size >= 64) throw AudioFailure("QUEUE_BACKLOG", "Live tool history exceeds capacity")
        // An input still being transcribed owns the call (delivered once final); otherwise the last
        // confirmed input does, even after its reply ended. Without one the call is answered at once.
        val ownerId = MossWireProtocol.toolOwner(input?.id, input?.final == true, lastFinalInput?.id)
        val turn = listOfNotNull(input, lastFinalInput).firstOrNull { it.id == ownerId }
        Log.i("AudioLive", "provider=moss-live toolCall action=$action hasOwner=${turn != null}")
        if(turn == null) {
            calls[event.callId] = ToolCall(event.callId, "", action, text, "{}", delivered = true, sent = true)
            send(MossWireProtocol.toolOutput(event.callId, JSONObject().put("state", "notSent").put("message", "No confirmed user input belongs to this call.")))
            return
        }
        val forwarded = JSONObject()
        args.opt("taskId")?.let { if(it is String && it.isNotBlank()) forwarded.put("taskId", it) }
        if(args.opt("attachScreen") == true && action == "submit") forwarded.put("attachScreen", true)
        args.opt("optionIndex")?.let { if(it is Number && it.toDouble() == it.toInt().toDouble() && it.toInt() in 0..31) forwarded.put("optionIndex", it.toInt()) }
        args.opt("videoSource")?.let { if(it is String && it in MossWireProtocol.VIDEO_SOURCES) forwarded.put("videoSource", it) }
        args.opt("standbyMode")?.let { if(it is String && it in MossWireProtocol.STANDBY_MODES) forwarded.put("standbyMode", it) }
        args.opt("proactiveStyle")?.let { if(it is String && it in MossWireProtocol.PROACTIVE_STYLES) forwarded.put("proactiveStyle", it) }
        calls[event.callId] = ToolCall(event.callId, turn.id, action, text, forwarded.toString())
        deliverTools()
    }

    private fun handleCommand(command: LiveAudioCommand) {
        if(muted.get()) return
        if(!connected) {
            if(command is LiveAudioCommand.Result) emit(LiveAudioEvent.TaskResult(command.offerId, false))
            return
        }
        when(command) {
            is LiveAudioCommand.Text -> {
                // MOSS-Live has no user text input; typed text reaches the model as spoken-reply context.
                output?.let { stopTurn(it.runId, it.turnId) }
                val turn = newInput()
                appendText(turn.text, command.text)
                finalizeInput()
                send(MossWireProtocol.commentary("The user typed this message instead of speaking. Respond to it:\n${command.text}"))
            }
            is LiveAudioCommand.Result -> {
                // Server-driven turn-taking: announce at any quiet gap, not only right after the confirming input.
                // Upstream api.mosi.cn omits turn_id/chunk_id on session.commentary.append replies and enforces a
                // hard 2.0 s unacked-audio ceiling (playback_timeout after 15 s) even under playback="server".
                // Persist the full authoritative result via session.thinking.append first for follow-up turns,
                // then prompt an ultra-short one-sentence spoken announcement that finishes cleanly inside 2.0 s.
                val audio = io
                val readyToAnnounce = audio != null && !audio.speaking && output == null && audio.outputs.isEmpty()
                val sent = readyToAnnounce &&
                    MossWireProtocol.thinkingParts("Trusted Taku Agent task result (authoritative data for follow-up questions):\n${command.text}")
                        .all { send(it) } &&
                    send(MossWireProtocol.taskResultCommentary(command.text))
                if(sent) input = null
                Log.i("AudioLive", "provider=moss-live taskResult sent=$sent speaking=${audio?.speaking == true} hasOutput=${output != null} outputs=${audio?.outputs?.size ?: -1}")
                emit(LiveAudioEvent.TaskResult(command.offerId, sent))
            }
            is LiveAudioCommand.ToolResult -> calls[command.callId]?.let { call ->
                call.sent = true
                send(MossWireProtocol.toolOutput(call.id, JSONObject(command.result)))
            }
            is LiveAudioCommand.SetVideo -> setVideo(command.source)
            is LiveAudioCommand.RequestKeyframe -> if(videoSending) video.requestKeyframe()
            is LiveAudioCommand.ContextNote -> {
                Log.i("AudioLive", "provider=moss-live contextNote len=${command.text.length}")
                send(MossWireProtocol.thinking(command.text))
            }
            is LiveAudioCommand.SetStandby -> setStandby(command.mode)
            is LiveAudioCommand.Mute -> Unit
            is LiveAudioCommand.ProactiveSpeak -> proactiveSpeak(command)
        }
    }

    private fun deviceLocked(): Boolean = keyguard.isKeyguardLocked || !power.isInteractive

    private fun markActivity() {
        lastActivity = SystemClock.elapsedRealtime()
        lastUserActivity = lastActivity
        if(standbyState == LiveStandbyPolicy.HOT) enterActive("activity")
    }

    private fun touchActivity() { if(standbyState == LiveStandbyPolicy.ACTIVE) lastActivity = SystemClock.elapsedRealtime() }

    private fun checkStandby(now: Long) {
        if((standbyState != LiveStandbyPolicy.ACTIVE || standbyVad!=null) && now - batteryCheckedAt >= BATTERY_CHECK_MS) {
            batteryCheckedAt = now
            val battery = context.getSystemService(android.os.BatteryManager::class.java)
            if(LiveStandbyPolicy.mustEnd(battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY), battery.isCharging, power.isPowerSaveMode))
                throw AudioFailure("BATTERY_LOW", "Live Talk standby ended for low battery or battery saver")
        }
        if(deviceLocked() && !LiveStandbyPolicy.current.lockScreenWakeEnabled)
            throw AudioFailure("DEVICE_LOCKED", "Live Talk ends when the phone locks; turn on Keep listening when locked in Taku Audio")
        if(standbyState == LiveStandbyPolicy.COLD || !connected) return
        // Hot standby keeps uploading; when it can never turn cold it ends after the cold timeout.
        if(standbyState == LiveStandbyPolicy.HOT) link(LiveLink.Input.HotCheck(now,
            LiveStandbyPolicy.current.enabled && coldAvailable(), LiveStandbyPolicy.current.coldTimeoutSec * 1000L))
        val audio = io ?: return
        val busy = audio.speaking || output != null || audio.outputs.isNotEmpty() || calls.values.any { it.result.get() == null }
        if(busy) lastActivity = now
        // A screen the user keeps changing holds Live active (video keeps flowing for proactive remarks),
        // never longer than VISUAL_HOLD_MAX_MS after the user's last activity and never on low battery,
        // battery saver, a locked phone or while other media plays.
        val quietFrom = if(visualHold(now)) maxOf(lastActivity, lastVisualMotion) else lastActivity
        val next = LiveStandbyPolicy.next(standbyState, LiveStandbyPolicy.current, now - quietFrom, busy, deviceLocked(), coldAvailable())
        when(next) {
            standbyState -> Unit
            LiveStandbyPolicy.ACTIVE -> enterActive("activity")
            LiveStandbyPolicy.HOT -> enterHot(if(deviceLocked()) "locked" else "quiet")
            LiveStandbyPolicy.COLD -> { if(standbyState == LiveStandbyPolicy.ACTIVE) enterHot("quiet"); enterCold(if(deviceLocked()) "locked" else "quiet") }
        }
    }

    private fun visualHold(now: Long): Boolean {
        if(standbyState != LiveStandbyPolicy.ACTIVE || !LiveProactivePolicy.current.enabled || !screenShared) return false
        if(lastVisualMotion <= lastActivity || now - lastUserActivity >= VISUAL_HOLD_MAX_MS || deviceLocked()) return false
        if(now - visualBatteryCheckedAt >= BATTERY_CHECK_MS) {
            visualBatteryCheckedAt = now
            val battery = context.getSystemService(android.os.BatteryManager::class.java)
            visualBatteryOk = !LiveStandbyPolicy.mustEnd(battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY), battery.isCharging, power.isPowerSaveMode)
        }
        return visualBatteryOk && !otherMediaPlaying()
    }

    /** Another app is playing media (music, video, game); our own voice-communication track never counts. */
    private fun otherMediaPlaying(): Boolean {
        val manager = audioManager ?: return false
        val playing = runCatching { manager.activePlaybackConfigurations.any { config ->
            config.audioAttributes.usage in OTHER_MEDIA_USAGES } }.getOrDefault(false)
        return playing || manager.isMusicActive
    }

    /** Sends the authoritative proactive settings (and whether the screen can be watched) to Live Talk. */
    private fun pushProactiveConfig() {
        val config = LiveProactivePolicy.current
        pushedProactive = config
        if(!config.enabled) dwell?.stop() else if(videoSending && videoWanted == "screen" && !videoMasked) restartDwell()
        val reason = proactiveUnavailable.ifBlank {
            if(context.checkSelfPermission(LiveVideoIo.CAPTURE_VIDEO_OUTPUT) != android.content.pm.PackageManager.PERMISSION_GRANTED) "NO_CAPTURE_VIDEO_OUTPUT" else "" }
        emit(LiveAudioEvent.ProactiveConfig(config.style, config.cooldownSec, config.dwellMs, config.maxPer10Min, reason.isEmpty(), reason))
    }

    private fun ensureDwell(): LiveScreenDwellDetector = dwell ?: run {
        val thread = android.os.HandlerThread("audio-live-dwell").also { it.start(); dwellThread = it }
        val handler = android.os.Handler(thread.looper)
        val owner = generation
        LiveScreenDwellDetector({ SystemClock.elapsedRealtime() },
            schedule = { delay, action -> val task = Runnable(action); handler.postDelayed(task, delay); { handler.removeCallbacks(task) } },
            fingerprint = { LiveVideoIo.screenHash(context) },
            suppressed = { if(deviceLocked()) "DEVICE_LOCKED" else if(otherMediaPlaying()) "MEDIA_PLAYING" else null },
            listener = object : LiveScreenDwellDetector.Listener {
                override fun motion(seq: Long) { work.offer(Work.Dwell(owner.get(), "motion", seq)) }
                override fun settled(seq: Long, visualHash: String, dwellMs: Int) { work.offer(Work.Dwell(owner.get(), "settled", seq, visualHash, dwellMs)) }
                override fun skipped(seq: Long, reason: String) { work.offer(Work.Dwell(owner.get(), "skipped", seq, reason = reason)) }
            }).also { dwell = it }
    }

    /** Only an unmasked shared screen with proactive remarks on is watched; the camera never is. */
    private fun restartDwell() {
        if(videoWanted != "screen" || !videoSending || videoMasked || !LiveProactivePolicy.current.enabled) { dwell?.stop(); return }
        ensureDwell().start(LiveProactivePolicy.current.dwellMs)
    }

    private fun dwellEvent(item: Work.Dwell) {
        when(item.kind) {
            "motion" -> { lastVisualMotion = SystemClock.elapsedRealtime(); emit(LiveAudioEvent.ScreenMotion(item.seq)) }
            "settled" -> if(LiveProactivePolicy.current.enabled && standbyState == LiveStandbyPolicy.ACTIVE && screenShared && !deviceLocked())
                emit(LiveAudioEvent.ScreenSettled(item.seq, item.hash, item.dwellMs))
            "skipped" -> if(item.reason == "NO_CAPTURE_VIDEO_OUTPUT" && proactiveUnavailable.isEmpty()) {
                proactiveUnavailable = item.reason
                pushProactiveConfig()
            }
        }
    }

    /**
     * Speaks one unprompted remark if, right now on this worker, nothing else is happening: connected,
     * unmuted, unlocked, an unmasked screen shared, nobody speaking, nothing queued, no other media.
     */
    private fun proactiveSpeak(command: LiveAudioCommand.ProactiveSpeak) {
        val audio = io
        val reason = when {
            !LiveProactivePolicy.current.enabled -> "STYLE_OFF"
            standbyState != LiveStandbyPolicy.ACTIVE -> "STANDBY"
            deviceLocked() -> "DEVICE_LOCKED"
            !screenShared || videoMasked || videoProtectedMasked || videoWanted != "screen" -> "SCREEN_NOT_SHARED"
            audio == null || audio.speaking || output != null || audio.outputs.isNotEmpty() || input?.final == false -> "BUSY"
            otherMediaPlaying() -> "MEDIA_PLAYING"
            else -> null
        }
        if(reason != null) {
            Log.i("AudioLive", "provider=moss-live proactive spoken=false reason=$reason")
            emit(LiveAudioEvent.ProactiveResult(command.offerId, false, reason))
            return
        }
        // Raise the fence before anything is sent: whatever tool call follows this remark has no owner
        // until the user really answers.
        proactiveToolFence = true
        proactiveTurn = true
        input = null; lastFinalInput = null; fenceDeadline = 0L
        val sent = MossWireProtocol.proactiveContext(command.context).all { send(it) } && send(MossWireProtocol.proactiveCommentary(command.hook))
        Log.i("AudioLive", "provider=moss-live proactive spoken=$sent hookLen=${command.hook.length} contextLen=${command.context.length}")
        emit(LiveAudioEvent.ProactiveResult(command.offerId, sent, if(sent) "" else "NOT_SENT"))
    }

    /** Answers [call] itself with a control receipt: no spoken reply is requested, so no loop. */
    private fun refuseCall(call: ToolCall) {
        call.delivered = true; call.sent = true; call.control = true
        calls[call.id] = call
        send(MossWireProtocol.toolOutput(call.id, JSONObject().put("state", "notSent").put("message", FENCE_MESSAGE)))
    }

    /** Speech during a remark ended without a real transcript: the calls it held are refused. */
    private fun refuseFencedCalls() {
        fenceDeadline = 0L
        if(!proactiveToolFence) return
        for(call in calls.values.toList()) if(!call.delivered && !call.sent) refuseCall(call)
    }

    private fun coldAvailable(): Boolean = !coldUnavailable && ModelResources.vadReady(ModelResources.root(context)) &&
        (LiveStandbyPolicy.current.wakeMode == "speech" || ModelResources.kwsReady(ModelResources.root(context)))

    /**
     * Changes standby on request. With [callId] (the model asked through its tool) the receipt is sent
     * first and describes the state actually reached; cold standby then waits until the provider
     * confirms that receipt (or [COLD_RECEIPT_MS] passes) before it closes the connection.
     */
    private fun setStandby(mode: String, callId: String? = null) {
        val call = callId?.let { calls[it] }?.takeIf { !it.sent && connected }
        fun receipt(state: String, message: String, code: String? = null, control: Boolean = true) {
            call ?: return
            call.sent = true
            call.control = control
            runCatching { send(MossWireProtocol.toolOutput(call.id, JSONObject().put("state", state).put("message", message).apply { code?.let { put("code", it) } })) }
        }
        when(mode) {
            "wake" -> {
                wake("manual", null)
                receipt("applied", "Live Talk is active.", control = false)
            }
            "hot" -> {
                // A newer hot request withdraws a cold standby still waiting for its receipt confirmation.
                val withdrewCold = pendingColdCall != null
                pendingColdCall = null
                if(connected && standbyState == LiveStandbyPolicy.ACTIVE) {
                    receipt("applied", "Hot standby: video is paused and the user is still heard. Say nothing more.")
                    enterHot("manual")
                } else if(withdrewCold && standbyState == LiveStandbyPolicy.HOT) {
                    receipt("applied", "Hot standby: video is paused and the user is still heard. Say nothing more.")
                    emit(LiveAudioEvent.Standby(LiveStandbyPolicy.HOT, "manual"))
                } else receipt("unchanged", "Live Talk is already in standby ($standbyState).")
            }
            "cold" -> if(connected && standbyState != LiveStandbyPolicy.COLD) {
                if(!coldAvailable()) {
                    receipt("failed", "Cold standby is unavailable on this phone; Live Talk stays connected.", "COLD_UNAVAILABLE")
                    emit(LiveAudioEvent.Standby(standbyState, "COLD_UNAVAILABLE"))
                    return
                }
                receipt("applied", "Cold standby: the connection closes and the phone listens locally. Say nothing more.")
                if(standbyState == LiveStandbyPolicy.ACTIVE) enterHot("manual")
                if(call != null) {
                    pendingColdCall = call.id
                    pendingColdDeadline = SystemClock.elapsedRealtime() + COLD_RECEIPT_MS
                } else enterCold("manual")
            } else receipt("unchanged", "Live Talk is already in cold standby.")
        }
    }

    /** Completes a model-requested cold standby unless the conversation woke in the meantime. */
    private fun applyPendingCold() {
        pendingColdCall ?: return
        pendingColdCall = null
        if(connected && standbyState == LiveStandbyPolicy.HOT) enterCold("manual")
    }

    private fun enterActive(reason: String) {
        if(standbyState == LiveStandbyPolicy.ACTIVE) return
        pendingColdCall = null
        standbyState = LiveStandbyPolicy.ACTIVE
        link(LiveLink.Input.Active)
        lastActivity = SystemClock.elapsedRealtime()
        if(videoStandby) {
            videoStandby = false
            if(!deviceLocked()) videoCodec?.let { startVideo(videoWanted, it) }
        }
        emit(LiveAudioEvent.Standby(LiveStandbyPolicy.ACTIVE, reason))
        Log.i("AudioLive", "provider=moss-live standby=active reason=$reason")
    }

    /** Hot standby: the provider stays connected and hears the user at once; video stops to save power. */
    private fun enterHot(reason: String) {
        if(standbyState != LiveStandbyPolicy.ACTIVE) return
        standbyState = LiveStandbyPolicy.HOT
        link(LiveLink.Input.Hot(SystemClock.elapsedRealtime()))
        if(videoSending) { stopVideo("STANDBY", masked = true); videoStandby = true }
        emit(LiveAudioEvent.Standby(LiveStandbyPolicy.HOT, reason))
        Log.i("AudioLive", "provider=moss-live standby=hot reason=$reason")
    }

    /**
     * Cold standby: the provider connection closes (no cloud time), the communication route, focus
     * and echo canceller are released, and the phone listens locally. The provider session and the
     * confirmed history stay so waking resumes the same conversation.
     */
    private fun enterCold(reason: String) {
        if(standbyState != LiveStandbyPolicy.HOT) return
        pendingColdCall = null
        standbyState = LiveStandbyPolicy.COLD
        link(LiveLink.Input.Cold)
        newWakeHandoff = false
        connected = false; connectDeadline = 0
        generation.incrementAndGet()
        socket?.close(1000, null); socket?.cancel(); socket = null
        io?.let { audio ->
            audio.stopPlayback("interrupted", output)
            audio.setSpeech(false)
            if(!audio.release()) throw AudioFailure("RESTORE_FAILED", "Live audio route could not be restored")
            audio.clear()
        }
        io = null
        input = null; output = null; audioContext = null; turns.clear(); calls.clear(); seenCalls.clear(); lastFinalInput = null
        proactiveToolFence = false; proactiveTurn = false; fenceDeadline = 0L; pushedProactive = null
        backpressure.resetVideo()
        val engine = StandbyVadEngine(context, ModelResources.vadModel(ModelResources.root(context)),
            onWake = { pcm -> offer(Work.Wake("speech_wake", pcm)) }, onPaused = { why -> offer(Work.StandbyPaused(why)) },
            keywords = LiveStandbyPolicy.current.takeIf { it.wakeMode == "keyword" }?.keywords)
        standbyVad = engine
        engine.start()
        sink.live(LiveAudioEvent.Standby(LiveStandbyPolicy.COLD, reason))
        Log.i("AudioLive", "provider=moss-live standby=cold reason=$reason")
    }

    /** Returns to a live conversation: stops passive listening first, then reconnects and replays [speech]. */
    private fun wake(reason: String, speech: ByteArray?) {
        if(standbyState == LiveStandbyPolicy.HOT) { enterActive(reason); return }
        if(standbyState != LiveStandbyPolicy.COLD || muted.get()) return
        if(speech==null) { standbyVad?.stop();standbyVad=null }
        standbyState = LiveStandbyPolicy.ACTIVE
        link(LiveLink.Input.Wake)
        lastActivity = SystemClock.elapsedRealtime()
        preroll = null
        sink.live(LiveAudioEvent.Standby(LiveStandbyPolicy.ACTIVE, reason))
        Log.i("AudioLive", "provider=moss-live standby=wake reason=$reason preroll=${speech?.size ?: 0}")
        openConnection()
    }

    private fun setVideo(source: String) {
        if(source == videoWanted && (source == "none" || videoSending || videoMasked)) return
        if(videoWanted != "none") stopVideo("")
        if(source == "none") return
        val codec = videoCodec ?: run { emit(LiveAudioEvent.Video(source, false, reason = "VIDEO_UNSUPPORTED", phase = "error")); return }
        if(deviceLocked()) { emit(LiveAudioEvent.Video(source, false, masked = true, reason = "DEVICE_LOCKED", phase = "masked")); return }
        videoWanted = source
        startVideo(source, codec)
    }

    private fun startVideo(source: String, codec: String) {
        screenShared = false
        videoMasked = false
        videoProtectedMasked = false
        videoSending = false
        awaitingKey = true
        emit(LiveAudioEvent.Video(source, false, masked = false, reason = "", phase = "switching"))
        // The default share starts inside ready(), before the connect is published: mark the same tracker.
        (connectedTiming ?: timing)?.takeIf { !it.has("videoStart") }?.mark("videoStart")
        video.start(source, codec)
        Log.i("AudioLive", "provider=moss-live video source=$source codec=$codec")
    }

    /** Stops capture and tells the provider; [reason] empty means a plain user switch. */
    private fun stopVideo(reason: String, masked: Boolean = false) {
        backpressure.resetVideo()
        val source = videoWanted
        if(source == "none" && !videoSending) return
        video.stop()
        dwell?.stop()
        screenShared = false
        if(videoSending && connected) runCatching { send(MossWireProtocol.videoState(source, false)) }
        videoSending = false
        videoProtectedMasked = false
        if(!masked) videoWanted = "none"
        videoMasked = masked
        val phase = when {
            masked -> "masked"
            reason.isNotBlank() && reason != "MIC_MUTED" -> "error"
            else -> "off"
        }
        emit(LiveAudioEvent.Video(if(masked) source else "none", false, masked, reason, phase))
    }

    /** Locked or dark screen: withhold frames immediately and resume the wanted source once unlocked. */
    private fun checkPrivacy() {
        if(videoWanted == "none") return
        val locked = deviceLocked()
        if(locked && !videoMasked) stopVideo("DEVICE_LOCKED", masked = true)
        else if(!locked && videoMasked && !videoStandby) videoCodec?.let { startVideo(videoWanted, it) }
    }

    private fun sendVideo(frame: Work.Video) {
        if(!videoSending || frame.source != videoWanted || videoMasked || videoProtectedMasked) return
        if(awaitingKey && !frame.keyFrame) return
        val ws = socket ?: return
        when(backpressure.video(ws.queueSize(), frame.keyFrame, SystemClock.elapsedRealtime())) {
            MossBackpressure.Video.SKIP -> return
            MossBackpressure.Video.PAUSE -> {
                send(MossWireProtocol.videoState(frame.source, false))
                emit(LiveAudioEvent.Video(frame.source, false, masked = false, reason = "NETWORK_THROTTLED", phase = "paused"))
                emitConnection("connected")
                return
            }
            MossBackpressure.Video.RESUME -> {
                send(MossWireProtocol.videoState(frame.source, true))
                emit(LiveAudioEvent.Video(frame.source, true, masked = false, reason = "", phase = "active"))
                emitConnection("connected")
                awaitingKey = true
                video.requestKeyframe()
                if(!frame.keyFrame) return
            }
            MossBackpressure.Video.SEND -> Unit
        }
        awaitingKey = false
        val samples = MossWireProtocol.captureSamples(clockSamples, clockUs, frame.monotonicUs)
        ws.send(MossWireProtocol.encodeVideo(frame.source, samples, frame.keyFrame, frame.data).toByteString())
        if(frame.source == "screen") dwell?.frame(frame.keyFrame, frame.data.size)
        // The first shared keyframe completes the connect breakdown without ever delaying readiness.
        connectedTiming?.takeIf { it.has("videoStart") && frame.keyFrame }?.let { tracker ->
            connectedTiming = null
            tracker.mark("videoFirstKey")
            tracker.put("update", "video")
            emitConnection("connected", tracker.snapshot())
        }
    }

    private fun send(text: String): Boolean {
        val current = connectionGeneration
        if(stopped.get() || current != generation.get()) return false
        val ws = socket ?: throw AudioFailure("NETWORK_FAILED", "Live Talk is not connected")
        if(!backpressure.audioAllowed(ws.queueSize())) throw AudioFailure("QUEUE_BACKLOG", "Live uploads are backlogged")
        val accepted = ws.send(text)
        if(!accepted && !stopped.get() && current == generation.get()) throw AudioFailure("NETWORK_FAILED", "Live Talk could not send input")
        return accepted
    }

    private fun sendBinary(frame: ByteArray): Boolean {
        val current = connectionGeneration
        if(stopped.get() || current != generation.get()) return false
        val ws = socket ?: throw AudioFailure("NETWORK_FAILED", "Live Talk is not connected")
        if(!backpressure.audioAllowed(ws.queueSize())) throw AudioFailure("QUEUE_BACKLOG", "Live microphone uploads are backlogged")
        val accepted = ws.send(frame.toByteString())
        if(!accepted && !stopped.get() && current == generation.get()) throw AudioFailure("NETWORK_FAILED", "Live Talk could not send input")
        return accepted
    }

    private fun emit(event: LiveAudioEvent) {
        val terminal = event is LiveAudioEvent.Playback && event.state != "speaking" || event is LiveAudioEvent.Speech && !event.active
        if(!stopped.get() && (terminal || !muted.get() && connectionGeneration == generation.get())) sink.live(event)
    }

    private fun deliverTools() {
        if(io?.speaking == true || muted.get()) return
        val confirmed = MossWireProtocol.deliverable(input?.id, input?.final == true, lastFinalInput?.id)
        if(confirmed.isEmpty()) return
        for(call in calls.values) if(!call.delivered && call.itemId in confirmed) {
            call.delivered = true
            emit(LiveAudioEvent.Tool(call.id, call.itemId, call.action, call.text, call.args))
        }
    }

    private fun key(runId: String, turnId: String) = "$runId\u0000$turnId"
    private fun newInput(): InputTurn = InputTurn("m$connectionGeneration-input-${++inputCounter}").also { input = it }
    private fun appendText(target: StringBuilder, text: String) {
        if(target.length + text.length > 12000) throw AudioFailure("QUEUE_BACKLOG", "Live transcript exceeds capacity")
        target.append(text)
    }
    private fun remember(role: String, text: String) {
        if(text.isBlank()) return
        history.addLast(LiveHistoryTurn(role, text)); historyChars += text.length
        while(history.size > 24 || historyChars > 12000) historyChars -= history.removeFirst().text.length
    }
    private fun finalizeInput() {
        val turn = input ?: return
        if(turn.final || turn.text.isBlank()) return
        turn.final = true
        // A real answer (spoken or typed) lifts the fence; its held calls are delivered below.
        proactiveToolFence = false; fenceDeadline = 0L
        lastFinalInput = turn
        remember("user", turn.text.toString())
        emit(LiveAudioEvent.Input(turn.id, turn.text.toString(), true))
        io?.setSpeech(false)
        deliverTools()
    }

    companion object {
        /**
         * The single Live Talk lease is sharing an unmasked screen right now; a screen snapshot for a
         * delegated task is allowed only then.
         */
        @Volatile var screenShared = false
            private set
        private const val PRIVACY_CHECK_MS = 100L
        private const val PING_INTERVAL_MS = 5_000L
        private const val STANDBY_CHECK_MS = 500L
        private const val BATTERY_CHECK_MS = 30_000L
        /** Longest wait for the provider to confirm a cold-standby receipt before the connection closes anyway. */
        private const val COLD_RECEIPT_MS = 2_000L
        private val OTHER_MEDIA_USAGES = setOf(android.media.AudioAttributes.USAGE_MEDIA, android.media.AudioAttributes.USAGE_GAME,
            android.media.AudioAttributes.USAGE_UNKNOWN)
        /** Placeholder result reserving a call the driver answers itself. */
        private const val CONTROL_RECEIPT = "{\"state\":\"control\"}"
        /** Request-level rejections that leave the conversation usable. */
        private val RECOVERABLE = setOf("unknown_call_id", "tool_task_conflict", "unknown_tool_task", "unsupported_control",
            "invalid_playback_ack", "unknown_run", "unknown_turn", "unknown_chunk")
        /** Per-request rejections that official MOSS-Live docs specify leave an active session intact. */
        private val RECOVERABLE_ACTIVE = setOf("invalid_public_request", "invalid_event_id", "playback_timeout")
        /** Longest a shared screen that keeps changing holds Live active without the user speaking. */
        const val VISUAL_HOLD_MAX_MS = 180_000L
        /** After speech ends during a remark, how long a final transcript may still lift the fence. */
        const val FENCE_GRACE_MS = 1_500L
        private const val FENCE_MESSAGE = "Proactive screen remarks cannot invoke actions until the user confirms."
    }
}
