package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.audio.AudioClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class LiveCaption(val id: String, val text: String, val final: Boolean) {
  fun json(idKey: String) = JSONObject().put(idKey, id).put("text", text).put("final", final)
}

internal data class LiveTaskView(val requestId: String?, val taskId: String?, val turnId: String?, val state: String, val version: Long, val error: String? = null, val progress: String? = null) {
  fun json() = JSONObject().put("requestId", requestId ?: JSONObject.NULL).put("taskId", taskId ?: JSONObject.NULL)
    .put("turnId", turnId ?: JSONObject.NULL).put("state", state).put("version", version).put("error", error ?: JSONObject.NULL)
    .put("progress", progress ?: JSONObject.NULL)
}

/** Shared screen or camera state reported by the Audio Engine; `masked` means frames are withheld for privacy. */
internal data class LiveVideoView(
  val source: String = "none",
  val active: Boolean = false,
  val masked: Boolean = false,
  val reason: String? = null,
  val phase: String = "off",
) {
  fun json() = JSONObject().put("source", source).put("active", active).put("masked", masked)
    .put("reason", reason ?: JSONObject.NULL).put("phase", phase)
}

/** Connection phase, auto-reconnect progress and measured signal quality shared by GUI and Agent. */
internal data class LiveConnectionView(
  val phase: String = "connecting",
  val attempt: Int = 0,
  val maxAttempts: Int = 0,
  val rttMs: Int? = null,
  val quality: String = "unknown",
  val uploadQueueBytes: Long = 0L,
  /**
   * Breakdown of the latest connect attempt (success or failure), in monotonic milliseconds: the
   * entry, app-side stages and the engine's network/handshake/audio stages. A stage not reached is
   * null. Kept across reconnects and close so GUI and Agent can read it afterwards.
   */
  val timings: JSONObject? = null,
) {
  fun json() = JSONObject().put("phase", phase).put("attempt", attempt).put("maxAttempts", maxAttempts)
    .put("rttMs", rttMs ?: JSONObject.NULL).put("quality", quality).put("uploadQueueBytes", uploadQueueBytes)
    .put("timings", timings?.let { JSONObject(it.toString()) } ?: JSONObject.NULL)
}

internal data class LiveTalkSnapshot(
  val sessionId: String,
  val threadId: String?,
  val provider: String? = null,
  val sequence: Long = 0,
  val generation: Long = 0,
  val lifecycle: String = "connecting",
  val muted: Boolean = false,
  val capturing: Boolean = false,
  val speech: Boolean = false,
  val playback: String = "stopped",
  val responseId: String? = null,
  val input: LiveCaption? = null,
  val output: LiveCaption? = null,
  val levels: List<Float> = emptyList(),
  val task: LiveTaskView? = null,
  val error: String? = null,
  /** Last failure code observed in this session; retained across close so GUI and Agent can inspect it. */
  val lastError: String? = null,
  /** The `ai-setup` service whose setup page fixes [error] (`fal` for a missing fal key), else null. */
  val setup: String? = null,
  val video: LiveVideoView = LiveVideoView(),
  /** Connection phase, reconnect attempt count and signal quality (RTT / upload queue). */
  val connection: LiveConnectionView = LiveConnectionView(),
  /** Every task this session tracks: the most recent ([task]) and older ones still running or unannounced. */
  val tasks: List<LiveTaskView> = emptyList(),
  /** `active`, `hot_standby` or `cold_standby`, as reported by the Audio Engine. */
  val standby: String = "active",
  /** The phone is locked: phone actions and private details wait until it is unlocked. */
  val lockScreenMode: Boolean = false,
  /** Proactive screen remark diagnostics (style, budgets, last outcome); never screen content. */
  val proactive: JSONObject? = null,
) {
  val open get() = lifecycle != "closed"
  val disclosure get() = when (provider.takeIf { lifecycle == "connecting" || lifecycle == "active" }) {
    "fal-grok" -> "Live Talk sends microphone audio, conversation context, and task details for spoken replies to Grok Voice via fal."
    "gemini-live" -> "Live Talk sends microphone audio, conversation context, and task details for spoken replies to Google Gemini Live."
    "moss-live" -> "Live Talk sends microphone audio, conversation context, and task details for spoken replies to MOSS-Live by MOSI."
    else -> LiveTalk.DISCLOSURE
  }

  fun json() = JSONObject().put("sessionId", sessionId).put("threadId", threadId ?: JSONObject.NULL)
    .put("sequence", sequence).put("generation", generation).put("lifecycle", lifecycle)
    .put("provider", provider ?: JSONObject.NULL).put("muted", muted).put("capturing", capturing).put("speech", speech)
    .put("playback", JSONObject().put("state", playback).put("responseId", responseId ?: JSONObject.NULL))
    .put("input", input?.json("itemId") ?: JSONObject.NULL)
    .put("output", output?.json("responseId")?.put("source", "generated") ?: JSONObject.NULL)
    .put("levels", JSONArray(levels)).put("task", task?.json() ?: JSONObject.NULL).put("error", error ?: JSONObject.NULL)
    .put("lastError", lastError ?: JSONObject.NULL)
    .put("setup", setup ?: JSONObject.NULL).put("video", video.json()).put("connection", connection.json())
    .put("tasks", JSONArray(tasks.map(LiveTaskView::json))).put("standbyState", standby).put("lockScreenMode", lockScreenMode)
    .put("proactive", proactive?.let { JSONObject(it.toString()) } ?: JSONObject.NULL)
}

internal class LiveTalk(
  private val context: Context,
  private val scope: CoroutineScope,
  private val delivery: LiveTalkDelivery,
  private val publish: (LiveTalkSnapshot) -> Unit,
  private val recoverHandoff: (String) -> Unit,
) {
  private class Permit {
    @Volatile var valid = true
  }

  private data class Command(val callId: String, val action: String, val inputs: List<LiveInput>, val version: Long, val permit: Permit,
    val target: Task? = null, val args: JSONObject = JSONObject())
  /** What a progress note changed on [task], so a refused note can be undone and sent again. */
  private data class ProgressNote(val task: Task, val state: String?, val progress: String?, val at: Long,
    val sentState: String? = null, val sentProgress: String? = null) {
    fun restore() { task.notedState = state; task.notedProgress = progress; task.lastProgressNotedAt = at }
    /** Only while nothing newer was noted since. */
    fun rollback() { if (task.notedState == sentState && task.notedProgress == sentProgress) restore() }
  }

  private class Task(val request: LiveRequest) {
    var receipt: LiveReceipt? = null
    var turnId: String? = null
    var state = "submitting"
    var terminal = false
    var replacementRequested = false
    var result: String? = null
    /** Identity of the pending user request (`live/task-read` `pendingKey`) while the task waits for the user. */
    var pendingKey: String? = null
    /** Outcome already announced, by [outcomeKey]: one announcement per terminal state or per distinct question. */
    var announcedKey: String? = null
    /** Latest bounded real-time step/activity summary reported by `live/task-read` while running. */
    var progress: String? = null
    /** Last state shared with the model as silent context. */
    var notedState: String? = null
    /** Last live step progress shared with the model as silent context. */
    var notedProgress: String? = null
    var lastProgressNotedAt: Long = 0L
    /** Outcome already announced without details while the phone was locked, by [outcomeKey]. */
    var lockedNoticeKey: String? = null
    /**
     * What an announcement of the current result is about. Each distinct question a task asks is its
     * own outcome (by the pending request's key; by its text from brokers that send no key), so a
     * second question asked before the next poll is still announced, and re-reading one is not.
     */
    val outcomeKey: String get() = if (state == "needs_user") "needs_user:${pendingKey ?: progress.orEmpty()}" else state
    /** A result the user has not been told about yet. */
    val unreported: Boolean get() = result != null && announcedKey != outcomeKey
    /** Outcome delivered in a `status` tool reply the engine has not confirmed yet; not announced meanwhile. */
    var statusOfferKey: String? = null
  }
  /**
   * Finished results carried by a `status` reply. They are held from announcements until the provider
   * confirms it received the reply (`ToolDelivered`), and count as reported only then; a refused reply,
   * a mute or reconnect, or no confirmation within [STATUS_CONFIRM_MS] releases them unreported.
   */
  private class StatusOffer(val callId: String, val delivered: List<Pair<Task, String>>)
  /** [private] false is the lock-screen notice that a task finished, without its content. */
  private data class Announcement(val offerId: String, val ipcId: String, val task: Task, val outcome: String, val private: Boolean = true)

  /** One connect attempt seen from the app: entry, app-side stages and when each step happened. */
  private class ConnectTiming(val entry: String, val startedAt: Long? = android.os.SystemClock.elapsedRealtime()) {
    val stages = JSONObject()
    var connectAt = 0L
    var boundAt = 0L
    var engineOpen: JSONObject? = null
    var finished = false
  }

  private class Session(threadId: String?, var handoff: Boolean) {
    var view = LiveTalkSnapshot(UUID.randomUUID().toString(), threadId)
    var timing = ConnectTiming("chat")
    /** A conversation still being created for a detached entry; requests wait for it instead of creating another. */
    var pendingThread: kotlinx.coroutines.Deferred<String>? = null
    val proactive = LiveProactiveGate { android.os.SystemClock.elapsedRealtime() }
    /** Latest visual sequence of the shared screen; an evaluation for an older one is stale. */
    var screenSeq = 0L
    /** Bumped on every user speech start or final input; an evaluation that saw it change is dropped. */
    var userInputs = 0L
    var proactiveJob: Job? = null
    /** The remark sent to the engine, by offer id, with its topic. */
    var proactiveOffer: Pair<String, String>? = null
    var proactiveIds = HashMap<String, String>()
    var client: AudioClient? = null
    var engineId: String? = null
    var openId: String? = null
    /** The engine session this conversation attached to after a wake word, instead of opening one. */
    var attachTo: String? = null
    var openMuted = false
    var muteId: String? = null
    var engineSequence = 0L
    var connected = false
    var everConnected = false
    /** Automatic reconnects used by this conversation; only a user's reconnect or a stable connection restores them. */
    var reconnectAttempts = 0
    /** An automatic reconnect of an established conversation is in progress. */
    var reconnecting = false
    /** When the current connection became ready (elapsed realtime), or 0 while not connected. */
    var connectedAt = 0L
    /** The video source the user (GUI, Agent or model) chose in this conversation; null keeps the engine default. */
    var videoIntent: String? = null
    /** Typed-text requests waiting for the engine's reply: IPC id to outcome (null on success, else the error code). */
    val textReplies = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<String?>>()
    /** Model standby requests by IPC id, so a refused request still answers its tool call. */
    val standbyCalls = HashMap<String, String>()
    /** `status` replies awaiting the provider's confirmation, by IPC id and by tool call id (see [StatusOffer]). */
    val statusReplies = HashMap<String, StatusOffer>()
    val statusCalls = HashMap<String, StatusOffer>()
    var reconnectJob: Job? = null
    /** Progress notes awaiting the engine's reply; a refused one is rolled back so it is sent again. */
    val progressNotes = HashMap<String, ProgressNote>()
    var lastNotedVideo: String? = null
    var permit = Permit()
    var version = 0L
    var handoffText: String? = null
    var handoffTextId: String? = null
    var videoId: String? = null
    /** Engine snapshot requests by IPC id, completed by the reply's file (or null when refused). */
    val snapshots = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<android.os.ParcelFileDescriptor?>>()
    var task: Task? = null
    var command: Command? = null
    var work: Job? = null
    var workWake: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var connecting: Job? = null
    var input: LiveInput? = null
    var afterInput = ""
    var announcement: Announcement? = null
    var awaitingResponse = false
    /** Bumped on every provider event; a quiet gap after speech means no reply is coming. */
    var activity = 0L
    var responseWatch: Job? = null
    /** Older tasks that keep running while a newer one is the session's [task]; bounded by [MAX_TASKS]. */
    val background = ArrayList<Task>()
    val seenInputs = HashSet<String>()
    /** (input, action, task, option) already handled; a provider repeating a call for the same input is refused. */
    val inputActions = HashSet<String>()
    val calls = HashSet<String>()
    val history = ArrayDeque<Pair<String, String>>()
  }

  private var session: Session? = null
  private var sequence = 0L
  val snapshot get() = session?.view
  val handingOff get() = session?.handoff == true

  /**
   * [entry] names what started this conversation for the connect breakdown: `chat`, `keep_talking`,
   * `power_key`, `always_on_wake` (engine-internal `wake`, `reconnect` and `unmute` are set here).
   */
  fun begin(threadId: String?, handoff: Boolean = false, entry: String = "chat") {
    val prior = session
    if (!handoff && prior != null && prior.view.open && prior.view.threadId == threadId) {
      if (prior.view.lifecycle !in setOf("disconnected", "failed")) return
      if (prior.handoff) return
      prior.reconnectJob?.cancel(); prior.reconnectJob = null
      prior.reconnectAttempts = 0
      prior.reconnecting = false
      prior.timing = ConnectTiming(entry)
      update(prior) { it.copy(lifecycle = "connecting", provider = null, error = null, setup = null, standby = "active",
        connection = LiveConnectionView(phase = "connecting", timings = it.connection.timings)) }
      return
    }
    close()
    val next = Session(threadId, handoff)
    next.timing = ConnectTiming(entry)
    session = next
    update(next) { it }
  }

  fun bindHandoff(threadId: String) {
    val s = session?.takeIf { it.view.lifecycle == "connecting" && it.view.generation == 0L } ?: return
    check(s.view.threadId == null || s.view.threadId == threadId)
    update(s) { it.copy(threadId = threadId) }
  }

  /**
   * Binds the conversation created in parallel with the connection of a detached entry. Unlike
   * [bindHandoff] it is valid after the connection started; it never replaces a conversation the
   * session already has (a request that could not wait created one).
   */
  fun bindThread(sessionId: String, threadId: String) {
    val s = session?.takeIf { it.view.sessionId == sessionId && it.view.open && it.view.threadId == null } ?: return
    update(s) { it.copy(threadId = threadId) }
  }

  /** Requests of [sessionId] wait for [thread] rather than creating a second conversation. */
  fun awaitThread(sessionId: String, thread: kotlinx.coroutines.Deferred<String>) {
    session?.takeIf { it.view.sessionId == sessionId && it.view.open }?.pendingThread = thread
  }

  /** App-side connect stage (`settingsReadMs`, `createThreadMs`, `releaseForLiveMs`) for [sessionId]'s current attempt. */
  fun noteConnectStage(sessionId: String, name: String, ms: Long) {
    session?.takeIf { it.view.sessionId == sessionId && it.view.open }?.timing?.stages?.put(name, ms)
  }

  fun finishHandoff(text: String?) {
    val s = session?.takeIf { it.handoff } ?: return
    s.handoff = false
    s.handoffText = text?.takeIf(String::isNotBlank)
  }

  /** A terminal error is retryable on the next entry; only a running/pending session stops. */
  fun toggleEntry(start: () -> Unit, stop: () -> Unit) {
    val current = snapshot
    if (current?.open == true && current.lifecycle !in setOf("failed", "disconnected")) stop()
    else start()
  }

  /**
   * Connects [sessionId] to the Audio Engine. With [attachTo] the engine already opened that Live
   * Talk session itself on a wake word; this conversation attaches to it instead of opening one.
   */
  fun connect(sessionId: String, attachTo: String? = null, audioOnly: Boolean = false) {
    val s = session?.takeIf { it.view.sessionId == sessionId && it.view.lifecycle == "connecting" && !it.handoff && it.client == null } ?: return
    s.reconnectJob?.cancel(); s.reconnectJob = null
    s.attachTo = attachTo
    // A fresh locked entry never requests video, including if keyguard appeared during admission.
    if (attachTo != null || audioOnly || locked() && s.view.generation == 0L) s.videoIntent = "none"
    refreshLock()
    if (s.timing.finished) s.timing = ConnectTiming(if (s.reconnecting) "reconnect" else s.timing.entry)
    s.timing.connectAt = android.os.SystemClock.elapsedRealtime()
    // A new engine connection numbers its screen changes from 1 again; the evaluation budget stays.
    s.screenSeq = 0
    val generation = s.view.generation + 1
    val connPhase = if (s.reconnecting) "reconnecting" else "connecting"
    update(s) { it.copy(generation = generation, error = if (s.reconnecting) it.error else null, setup = null,
      connection = LiveConnectionView(phase = connPhase, attempt = if (s.reconnecting) s.reconnectAttempts else 0,
        maxAttempts = if (s.reconnecting) MAX_AUTO_RECONNECT else 0)) }
    s.engineSequence = 0
    lateinit var client: AudioClient
    val listener = object : AudioClient.Listener {
      override fun file(id: String, descriptor: android.os.ParcelFileDescriptor) {
        val waiter = s.snapshots.remove(id)
        if (s.client !== client || waiter == null || !waiter.complete(descriptor)) runCatching { descriptor.close() }
      }

      override fun connected() {
        if (s.client !== client) return
        if (s.timing.boundAt == 0L) s.timing.boundAt = android.os.SystemClock.elapsedRealtime()
        val history = JSONArray(s.history.map { (role, text) -> JSONObject().put("role", role).put("text", text) })
        s.openMuted = s.view.muted
        // The engine replies to an attach like an open, then replays what happened before it.
        s.openId = if (attachTo != null) send(s, "audio.session.attach", JSONObject().put("sessionId", attachTo))
        // A replacement connection restores the conversation's video choice before any capture starts.
        else send(s, "audio.session.open", JSONObject().put("purpose", "LIVE_TALK")
          .put("requestKey", UUID.randomUUID().toString()).put("muted", s.view.muted).put("history", history)
          .apply { s.videoIntent?.let { put("video", it) } })
      }

      override fun event(event: String) {
        if (s.client !== client) return
        try {
          receive(s, JSONObject(event))
        } catch (_: Exception) {
          disconnect(s, "PROVIDER_PROTOCOL_ERROR")
        }
      }

      override fun failed(message: String) {
        if (s.client === client) disconnect(s, "ENGINE_UNAVAILABLE")
      }
    }
    // A spare bound while the entry was being admitted is adopted once; otherwise bind now.
    val warm = takeSpare()
    client = warm?.client ?: AudioClient(context, listener)
    s.client = client
    if (warm != null) s.timing.stages.put("spareClient", true)
    s.connecting = scope.launch {
      delay(30_000)
      if (s.client === client && !s.connected) disconnect(s, "CONNECT_TIMEOUT")
    }
    try {
      // Promote AudioEngineService from our foreground process before binding so Android grants WIU mic/camera access.
      // Reconnect keeps the engine's existing foreground ownership. A failed best-effort
      // re-promotion must not prevent the normal bind/open path from rechecking admission.
      // An attached wake session already runs under the engine's own foreground service.
      if (attachTo == null && !client.promoteForeground(camera = s.videoIntent == "camera") && generation == 1L) {
        disconnect(s, "FOREGROUND_REQUIRED")
        return
      }
      if (warm != null) {
        warm.target = listener
        when {
          warm.dead -> listener.failed("Audio engine unavailable")
          warm.configured -> listener.connected()
        }
      } else client.connect()
    } catch (_: Exception) {
      disconnect(s, "ENGINE_UNAVAILABLE")
    }
    s.view.threadId?.let { thread ->
      if (s.task == null) scope.launch {
        val pending = try { delivery.reconcileArchived(thread, s.view.sessionId) } catch (_: GatewayException) { null }
        if (pending != null && session === s && s.view.open && s.task == null && s.command == null) {
          val task = LiveTaskView(pending.requestId, null, null, "deliveryUnknown", s.version)
          update(s) { it.copy(task = task) }
        }
      }
    }
    ensureWork(s)
  }

  /**
   * An Audio Engine connection bound and handshaken while an entry is still being admitted (settings,
   * conversation, microphone release). The next [connect] adopts it once; it never opened a session,
   * is never shared with dictation and is closed if nobody adopts it within [SPARE_IDLE_MS].
   */
  private class Spare {
    lateinit var client: AudioClient
    var target: AudioClient.Listener? = null
    var configured = false
    var dead = false
  }
  private var spare: Spare? = null
  private var spareExpiry: Job? = null

  fun prewarm() {
    if (spare?.dead == true) dropSpare()
    if (spare != null || session?.client != null) return
    val next = Spare()
    next.client = AudioClient(context, object : AudioClient.Listener {
      override fun connected() { next.configured = true; next.target?.connected() }
      override fun event(event: String) { next.target?.event(event) }
      override fun failed(message: String) {
        next.dead = true
        next.target?.failed(message)
        if (next.target == null && spare === next) dropSpare()
      }
      override fun file(id: String, descriptor: android.os.ParcelFileDescriptor) {
        next.target?.file(id, descriptor) ?: runCatching { descriptor.close() }
      }
    })
    spare = next
    try { next.client.connect() } catch (_: Exception) { dropSpare(); return }
    spareExpiry?.cancel()
    spareExpiry = scope.launch { delay(SPARE_IDLE_MS); if (spare === next) dropSpare() }
  }

  private fun takeSpare(): Spare? {
    val taken = spare ?: return null
    spare = null
    spareExpiry?.cancel(); spareExpiry = null
    if (taken.dead) { runCatching { taken.client.close() }; return null }
    return taken
  }

  private fun dropSpare() {
    val old = spare ?: return
    spare = null
    spareExpiry?.cancel(); spareExpiry = null
    if (old.target == null) runCatching { old.client.close() }
  }

  fun close() {
    val s = session?.takeIf { it.view.open } ?: return
    s.reconnectJob?.cancel(); s.reconnectJob = null
    release(s)
    s.handoff = false
    s.handoffText = null
    update(s) { it.copy(lifecycle = "closed", capturing = false, speech = false, playback = "stopped", input = null,
      output = null, responseId = null, levels = emptyList(), error = null, lastError = it.error ?: it.lastError, setup = null,
      video = LiveVideoView(), connection = LiveConnectionView(phase = "idle", timings = it.connection.timings)) }
    dropSpare()
  }

  /** Whether a live engine connection of the open conversation is (being) attached to [engineSession]. */
  fun attachedTo(engineSession: String): Boolean = session?.let {
    it.view.open && it.client != null && it.attachTo == engineSession && it.view.lifecycle !in setOf("failed", "disconnected", "closed")
  } == true

  fun failHandoff(code: String) {
    session?.let { disconnect(it, code) }
  }

  fun setMuted(muted: Boolean) {
    val s = session ?: return
    if (s.view.muted == muted) return
    revokeInput(s)
    clearStatusReplies(s)
    s.connected = false
    if (!muted) s.timing = ConnectTiming("unmute")
    s.handoffText = null
    s.handoffTextId = null
    update(s) { it.copy(muted = muted, capturing = false, speech = false, video = LiveVideoView(),
      lifecycle = if (!muted && s.engineId != null) "connecting" else it.lifecycle,
      generation = if (!muted && s.engineId != null) it.generation + 1 else it.generation,
      playback = if (it.playback == "speaking") "interrupted" else it.playback, input = null, levels = emptyList()) }
    s.engineId?.let { id ->
      s.openMuted = muted
      s.muteId = send(s, "audio.live.mute", JSONObject().put("sessionId", id).put("muted", muted))
    }
  }

  private fun update(s: Session, change: (LiveTalkSnapshot) -> LiveTalkSnapshot) {
    val next = change(s.view)
    s.view = next.copy(sequence = ++sequence)
    publish(s.view)
  }

  private fun release(s: Session) {
    s.proactiveJob?.cancel(); s.proactiveJob = null; s.proactiveOffer = null
    s.proactive.disconnected()
    s.snapshots.values.forEach { it.complete(null) }
    s.snapshots.clear()
    s.textReplies.values.forEach { it.complete("SESSION_CHANGED") }
    s.textReplies.clear()
    s.standbyCalls.clear()
    clearStatusReplies(s)
    s.connectedAt = 0L
    revokeInput(s)
    s.connected = false
    s.connecting?.cancel()
    val client = s.client
    s.client = null
    s.engineId?.let { id -> runCatching { client?.cancel(id) } }
    runCatching { client?.close() }
    s.engineId = null
    s.openId = null
    // The engine session id is process-local: after this connection is gone the same id may name a new session.
    s.attachTo = null
    s.muteId = null
    s.afterInput = ""
    s.announcement = null
  }

  private fun revokeInput(s: Session) {
    s.permit.valid = false
    s.permit = Permit()
    s.input = null
    s.awaitingResponse = false
    s.responseWatch?.cancel()
    s.responseWatch = null
    s.command?.permit?.valid = false
    s.command = null
  }

  private fun disconnect(s: Session, code: String) {
    if (session !== s || !s.view.open) return
    s.reconnectJob?.cancel(); s.reconnectJob = null
    finishTiming(s, null, code)
    // The retry budget belongs to the conversation: a handshake that drops again soon after does not
    // restore it. Only a connection that stayed up for STABLE_CONNECTION_MS (or a user's reconnect) does.
    val connectedAt = s.connectedAt
    if (connectedAt > 0L && android.os.SystemClock.elapsedRealtime() - connectedAt >= STABLE_CONNECTION_MS) s.reconnectAttempts = 0
    release(s)
    s.handoff = false
    val text = s.handoffText
    s.handoffText = null
    s.handoffTextId = null
    if (text != null) recoverHandoff(text)
    val provider = s.view.provider
    // MOSS-Live retries inside the Audio Engine with the audio route and foreground service held, and
    // reports `reconnecting` meanwhile; when it closes, its own retries are already used up.
    val retryable = code in AUTO_RETRY_ERRORS && provider !in ENGINE_RECONNECT_PROVIDERS && s.everConnected && !s.view.muted &&
      s.reconnectAttempts < MAX_AUTO_RECONNECT
    s.reconnecting = retryable
    if (retryable) {
      val attempt = ++s.reconnectAttempts
      val backoffMs = 1_500L shl (attempt - 1)
      update(s) { it.copy(lifecycle = "connecting", error = code, lastError = code, setup = null, video = LiveVideoView(),
        connection = LiveConnectionView(phase = "reconnecting", attempt = attempt, maxAttempts = MAX_AUTO_RECONNECT,
          timings = it.connection.timings),
        capturing = false, speech = false, playback = if (it.playback == "speaking") "interrupted" else it.playback,
        input = it.input?.takeIf(LiveCaption::final), levels = emptyList()) }
      s.reconnectJob = scope.launch {
        delay(backoffMs)
        if (session === s && s.view.open && s.view.lifecycle == "connecting" && s.client == null) {
          s.timing = ConnectTiming("reconnect")
          connect(s.view.sessionId)
        }
      }
      return
    }
    val nextLifecycle = if (code in CONNECTION_ERRORS) "disconnected" else "failed"
    update(s) { it.copy(lifecycle = nextLifecycle, error = code, lastError = code, video = LiveVideoView(),
      connection = LiveConnectionView(phase = nextLifecycle, attempt = s.reconnectAttempts,
        maxAttempts = if (s.reconnectAttempts > 0) MAX_AUTO_RECONNECT else 0, timings = it.connection.timings),
      setup = provider?.let { accepted -> LiveTalkSetup.service(code, accepted, null) },
      capturing = false, speech = false, playback = if (it.playback == "speaking") "interrupted" else it.playback,
      input = it.input?.takeIf(LiveCaption::final), levels = emptyList()) }
    if (provider == null && LiveTalkSetup.missingKey(code)) resolveSetup(s, code)
  }

  /**
   * The engine refused the open request before naming a provider, so a missing key may be fal's or
   * Gemini's: ask Taku Audio which one, and offer the fal connection card only for fal. The answer
   * applies to this exact failure; a reconnect or close in the meantime discards it.
   */
  private fun resolveSetup(s: Session, code: String) {
    val generation = s.view.generation
    scope.launch {
      val settings = withContext(Dispatchers.IO) { LiveTalkSetup.readAudioSettings(context) }
      val service = LiveTalkSetup.service(code, null, settings) ?: return@launch
      val same = session === s && s.view.open && s.view.generation == generation && s.view.error == code
      if (same) update(s) { it.copy(setup = service) }
    }
  }

  private fun send(s: Session, method: String, args: JSONObject): String? = try {
    s.client?.call(method, args)
  } catch (_: Exception) {
    disconnect(s, "ENGINE_UNAVAILABLE")
    null
  }

  private fun receive(s: Session, message: JSONObject) {
    if (message.optString("type") == "response") {
      val id = message.getString("id")
      val ok = message.optBoolean("ok")
      val code = message.optJSONObject("error")?.optString("code").orEmpty().ifBlank { "ENGINE_UNAVAILABLE" }
      when (id) {
        s.openId -> {
          if (!ok) return disconnect(s, code)
          val result = message.getJSONObject("result")
          val engine = result.getString("sessionId")
          if (s.engineId != null && s.engineId != engine) return disconnect(s, "PROVIDER_PROTOCOL_ERROR")
          s.engineId = engine
          s.timing.engineOpen = result.optJSONObject("connectTiming")
          val provider = (result.opt("profileId") as? String)?.takeIf(String::isNotBlank)
            ?: return disconnect(s, "PROVIDER_PROTOCOL_ERROR")
          update(s) { it.copy(provider = provider) }
          syncInitialMute(s, engine)
        }
        s.muteId -> if (!ok) disconnect(s, code)
        s.handoffTextId -> {
          // A waking engine answers LIVE_CONNECTING; the text is sent again once it reconnects.
          if (!ok && code == "LIVE_CONNECTING") { s.handoffTextId = null; return }
          if (!ok) return disconnect(s, code)
          s.handoffText = null
          s.handoffTextId = null
        }
        s.announcement?.ipcId -> if (!ok) { s.announcement = null; ensureWork(s) }
        in s.snapshots.keys -> if (!ok) s.snapshots.remove(id)?.complete(null)
        // A refused note (LIVE_CONNECTING while the engine reconnects) was never seen by the model.
        in s.progressNotes.keys -> s.progressNotes.remove(id)?.let { if (!ok) it.rollback() }
        in s.textReplies.keys -> s.textReplies.remove(id)?.complete(if (ok) null else code)
        // The engine only queued an accepted reply; the provider's ToolDelivered confirms it reached the model.
        in s.statusReplies.keys -> s.statusReplies.remove(id)?.let { offer -> if (!ok) releaseStatusOffer(s, offer) }
        in s.standbyCalls.keys -> s.standbyCalls.remove(id)?.let { call ->
          // The engine answers an accepted request's tool call itself; a refused one is answered here.
          if (!ok) toolReply(s, call, "failed", "Could not change standby ($code).", code)
        }
        s.videoId -> {
          s.videoId = null
          // A refused video request leaves the voice session running; it only reports why.
          if (!ok) update(s) { it.copy(video = LiveVideoView("none", active = false, masked = false, reason = code, phase = "error")) }
        }
      }
      return
    }
    val data = message.optJSONObject("data") ?: return
    val engine = data.optString("sessionId")
    if (engine.isBlank() || s.engineId != null && s.engineId != engine) return
    s.engineId = engine
    syncInitialMute(s, engine)
    val seq = data.optLong("sequence")
    if (seq > 0L && seq <= s.engineSequence) return
    if (seq > 0L) s.engineSequence = seq
    when (data.optString("kind", data.optString("type"))) {
      "Running" -> if (s.view.muted) {
        s.connecting?.cancel()
        update(s) { it.copy(lifecycle = "active", capturing = false) }
      }
      "Closed" -> disconnect(s, data.optString("reason").ifBlank { "ENGINE_UNAVAILABLE" })
      "Level" -> if (s.view.capturing) {
        val level = data.optDouble("level", Double.NaN)
        if (level.isFinite()) update(s) { it.copy(levels = (it.levels + level.coerceIn(0.0, 1.0).toFloat()).takeLast(VoiceState.LEVEL_HISTORY)) }
      }
      "Live" -> liveEvent(s, data.getJSONObject("live"))
    }
  }

  /**
   * Merges the engine's breakdown into the current attempt. `connected` finishes it as a success; a
   * `failed` breakdown waits for the session's close, which finishes it with the failure code. An
   * engine-internal reconnect (cold standby wake) arrives with no app attempt and is recorded as `wake`.
   */
  private fun engineTiming(s: Session, phase: String, engine: JSONObject) {
    if (engine.optString("update") == "video") {
      // The first shared keyframe completes the breakdown of the connection already reported.
      val merged = s.view.connection.timings?.let { JSONObject(it.toString()) } ?: return
      merged.put("videoStartMs", engine.opt("videoStartMs") ?: JSONObject.NULL)
      update(s) { it.copy(connection = it.connection.copy(timings = merged)) }
      return
    }
    if (s.timing.finished) s.timing = ConnectTiming("wake", startedAt = null)
    s.timing.stages.put("engine", engine)
    if (phase == "connected") finishTiming(s, engine, null)
  }

  /** Completes the current attempt once (success when [failure] is null) and logs one line. */
  private fun finishTiming(s: Session, engine: JSONObject?, failure: String?) {
    val t = s.timing
    if (t.finished) return
    t.finished = true
    val now = android.os.SystemClock.elapsedRealtime()
    val source = engine ?: t.stages.optJSONObject("engine")
    val merged = JSONObject().put("entry", t.entry).put("ok", failure == null).put("failure", failure ?: source?.opt("failure") ?: JSONObject.NULL)
    for (key in listOf("settingsReadMs", "createThreadMs", "releaseForLiveMs")) merged.put(key, t.stages.opt(key) ?: JSONObject.NULL)
    merged.put("preConnectMs", t.startedAt?.takeIf { t.connectAt > 0L }?.let { t.connectAt - it } ?: JSONObject.NULL)
    merged.put("bindAndCapsMs", if (t.connectAt > 0L && t.boundAt > 0L) t.boundAt - t.connectAt else JSONObject.NULL)
    merged.put("spareClient", t.stages.optBoolean("spareClient"))
    merged.put("configRefreshMs", t.engineOpen?.opt("configRefreshMs") ?: JSONObject.NULL)
    merged.put("configCacheHit", t.engineOpen?.opt("configCacheHit") ?: JSONObject.NULL)
    source?.let { e -> for (key in e.keys()) if (key !in setOf("ok", "failure", "update")) merged.put(key, e.get(key)) }
    merged.put("totalConnectMs", t.startedAt?.let { now - it } ?: source?.opt("totalEngineMs") ?: JSONObject.NULL)
    android.util.Log.i("LiveTalk", "connectTiming " + merged.keys().asSequence().joinToString(" ") { key -> "$key=${merged.opt(key)}" })
    update(s) { it.copy(connection = it.connection.copy(timings = merged)) }
  }

  private fun publishProactive(s: Session) {
    val diagnostics = s.proactive.json()
    if (s.view.proactive?.toString() != diagnostics.toString()) update(s) { it.copy(proactive = diagnostics) }
  }

  /** Why the conversation itself should stay quiet now, or null. */
  private fun proactiveBlocker(s: Session): String? = when {
    !s.connected || s.view.muted || s.view.lifecycle != "active" -> "NOT_CONNECTED"
    locked() -> "DEVICE_LOCKED"
    s.view.standby != "active" -> "STANDBY"
    s.view.video.source != "screen" || !s.view.video.active || s.view.video.masked -> "SCREEN_NOT_SHARED"
    s.view.speech || s.awaitingResponse || s.view.playback == "speaking" || s.announcement != null -> "CONVERSATION_ACTIVE"
    s.command != null -> "TASK_PENDING"
    context.getSystemService(android.media.AudioManager::class.java)?.isMusicActive == true -> "MEDIA_PLAYING"
    else -> null
  }

  /**
   * The shared screen settled: within the budgets, take one screenshot and let the System AI vision
   * judge decide. Anything that changed meanwhile (screen, user speech, lock, a late answer) drops it.
   */
  private fun screenSettled(s: Session, seq: Long) {
    if (s.proactive.admit(proactiveBlocker(s)) != null) { publishProactive(s); return }
    publishProactive(s)
    val style = s.proactive.style
    val started = android.os.SystemClock.elapsedRealtime()
    val inputs = s.userInputs
    s.proactiveJob = scope.launch {
      var outcome = "silent"; var reason = ""
      try {
        val shot = snapshot(s)
        if (shot == null) { outcome = "skipped"; reason = "SCREENSHOT_UNAVAILABLE"; return@launch }
        val result = try {
          withTimeoutOrNull(LiveProactiveGate.EVALUATION_DEADLINE_MS) {
            delivery.proactiveEvaluate(s.view.sessionId, style, seq, s.proactive.recentTopics(), shot)
          }
        } catch (failure: GatewayException) { outcome = "error"; reason = failure.code; return@launch }
        // The delivery closes it; a cancellation before the call starts must not leak it either.
        finally { runCatching { shot.close() } }
        if (result == null) { outcome = "error"; reason = "PROACTIVE_TIMEOUT"; return@launch }
        if (!result.optBoolean("speak")) { reason = result.optString("reason").ifBlank { "MODEL_DECLINED" }; return@launch }
        val topic = result.optString("topicKey").take(64)
        val hook = result.optString("hook").trim().take(120)
        val observation = result.optString("context").trim().take(600)
        reason = when {
          session !== s || !s.view.open -> "SESSION_CHANGED"
          android.os.SystemClock.elapsedRealtime() - started > LiveProactiveGate.EVALUATION_DEADLINE_MS -> "STALE"
          s.screenSeq != seq -> "SCREEN_CHANGED"
          // Anything the user said meanwhile, even a short turn that already ended, wins.
          s.userInputs != inputs -> "USER_SPOKE"
          proactiveBlocker(s) != null -> proactiveBlocker(s)!!
          hook.isBlank() || observation.isBlank() -> "INVALID_MODEL_OUTPUT"
          s.proactive.duplicate(topic) -> "DUPLICATE_TOPIC"
          else -> ""
        }
        if (reason.isNotEmpty()) { outcome = "dropped"; return@launch }
        val offer = UUID.randomUUID().toString()
        s.proactiveOffer = offer to topic
        if (send(s, "audio.live.proactive", JSONObject().put("sessionId", s.engineId).put("offerId", offer)
            .put("context", observation).put("hook", hook)) == null) { s.proactiveOffer = null; outcome = "error"; reason = "ENGINE_UNAVAILABLE" }
        else outcome = "offered"
      } finally {
        if (session === s) {
          s.proactive.evaluated(outcome, reason)
          publishProactive(s)
        }
      }
    }
  }

  /**
   * Voice `proactive`: changes only the persisted style, through Taku Audio's authoritative settings
   * (read-modify-write there keeps cooldown, dwell and the budget). Locked phones are refused before this.
   */
  private fun handleLiveProactiveTool(s: Session, callId: String, style: String?) {
    if (style == null || style !in LiveProactiveGate.STYLES) {
      toolReply(s, callId, "notSent", "proactiveStyle must be off, helpful or companion.")
      return
    }
    scope.launch {
      val code = try { withContext(Dispatchers.IO) { delivery.configureProactiveStyle(style) }; null }
        catch (failure: GatewayException) { failure.code }
      if (session !== s || !s.view.open) return@launch
      if (code == null) toolReply(s, callId, "applied", "Unprompted screen remarks are now $style.")
      else toolReply(s, callId, "failed", "Could not change unprompted screen remarks ($code).", code)
    }
  }

  private fun syncInitialMute(s: Session, engine: String) {
    if (s.openMuted == s.view.muted) return
    s.openMuted = s.view.muted
    s.muteId = send(s, "audio.live.mute", JSONObject().put("sessionId", engine).put("muted", s.openMuted))
  }

  private fun liveEvent(s: Session, value: JSONObject) {
    val kind = value.getString("kind")
    // The engine follows headsets itself; a route switch is not conversation activity.
    if (kind == "Route") return
    if (kind == "TaskResult") {
      val offer = s.announcement?.takeIf { it.offerId == value.getString("offerId") } ?: return
      s.announcement = null
      if (value.getBoolean("sent")) {
        if (offer.private) offer.task.announcedKey = offer.outcome else offer.task.lockedNoticeKey = offer.outcome
      } else {
        ensureWork(s)
      }
      return
    }
    if (kind == "ToolDelivered") {
      // The provider created this tool call's output item: a status reply's results reached the model.
      s.statusCalls.remove(value.getString("callId"))?.let { offer ->
        s.statusReplies.values.removeAll { it === offer }
        for ((task, key) in offer.delivered) {
          if (task.statusOfferKey == key) task.statusOfferKey = null
          if (task.outcomeKey == key) task.announcedKey = key
        }
      }
      return
    }
    if (kind == "Standby") {
      update(s) { it.copy(standby = value.getString("state")) }
      return
    }
    if (kind == "Connection") {
      val phase = value.optString("phase").ifBlank { "connecting" }
      val rtt = value.opt("rttMs").let { if (it is Number) it.toInt() else null }
      val quality = value.optString("quality").ifBlank { "unknown" }
      val queued = value.optLong("uploadQueueBytes", 0L)
      value.optJSONObject("timings")?.let { engine -> engineTiming(s, phase, engine) }
      // The engine started reconnecting an established conversation by itself. Notes it accepted but
      // had not sent yet died with the old connection, so every task's progress is shared again once
      // connected (the regular poll sends it once); replies to notes from before do not roll anything back.
      if (phase in ENGINE_RECONNECT_PHASES && s.view.provider in ENGINE_RECONNECT_PROVIDERS &&
        s.view.lifecycle == "active" && s.view.connection.phase !in ENGINE_RECONNECT_PHASES) {
        s.progressNotes.clear()
        (listOfNotNull(s.task) + s.background).forEach { task ->
          task.notedState = null; task.notedProgress = null; task.lastProgressNotedAt = 0L
        }
      }
      update(s) {
        val retrying = s.reconnecting && phase != "connected"
        it.copy(connection = LiveConnectionView(
          phase = if (retrying) "reconnecting" else phase,
          attempt = if (retrying) s.reconnectAttempts else 0,
          maxAttempts = if (retrying) MAX_AUTO_RECONNECT else 0,
          rttMs = rtt ?: it.connection.rttMs,
          quality = if (quality != "unknown") quality else it.connection.quality,
          uploadQueueBytes = queued,
          timings = it.connection.timings,
        ))
      }
      return
    }
    if (kind == "ProactiveConfig") {
      s.proactive.configure(value.getString("style"), value.getInt("cooldownSec"), value.getInt("maxPer10Min"),
        value.optBoolean("available"), value.optString("reason"))
      if (value.getString("style") == "off") { s.proactiveJob?.cancel(); s.proactiveJob = null }
      publishProactive(s)
      return
    }
    // The visual sequence belongs to one engine connection (a new one restarts at 1), so the latest
    // event is the current screen; release() cancels any evaluation of the previous connection.
    if (kind == "ScreenMotion") { s.screenSeq = value.getLong("seq"); s.proactive.tick(); return }
    if (kind == "ScreenSettled") { s.screenSeq = value.getLong("seq"); screenSettled(s, value.getLong("seq")); return }
    if (kind == "ProactiveResult") {
      val offer = s.proactiveOffer?.takeIf { it.first == value.getString("offerId") } ?: return
      s.proactiveOffer = null
      if (value.optBoolean("spoken")) s.proactive.spoke(offer.second)
      else s.proactive.note("refused", value.optString("reason"))
      publishProactive(s)
      return
    }
    if (kind == "Video") {
      val source = value.getString("source")
      val active = value.getBoolean("active")
      val masked = value.optBoolean("masked")
      val reason = value.optString("reason").ifBlank { null }
      val phase = value.optString("phase").ifBlank {
        when {
          active -> "active"
          masked -> "masked"
          reason == "NETWORK_THROTTLED" -> "paused"
          reason != null -> "error"
          else -> "off"
        }
      }
      val nextVideo = LiveVideoView(source, active, masked, reason, phase)
      update(s) { it.copy(video = nextVideo) }
      noteVideo(s, nextVideo)
      return
    }
    if (kind == "Mic") {
      val muted = value.getBoolean("muted")
      if (muted == s.view.muted) {
        s.connected = !muted
        if (!muted) {
          s.everConnected = true
          s.reconnecting = false
          s.connectedAt = android.os.SystemClock.elapsedRealtime()
          s.reconnectJob?.cancel(); s.reconnectJob = null
        }
        s.connecting?.cancel()
        update(s) { it.copy(lifecycle = "active", capturing = !muted, error = null, standby = "active",
          connection = if (!muted) it.connection.copy(phase = "connected", attempt = 0, maxAttempts = 0)
            else it.connection.copy(phase = "idle", attempt = 0, maxAttempts = 0)) }
        if (!muted) {
          s.afterInput = ""
          s.announcement = null
          s.handoffText?.takeIf { s.handoffTextId == null }?.let { text ->
            s.handoffTextId = send(s, "audio.live.text", JSONObject().put("sessionId", s.engineId).put("text", text))
          }
          if (s.view.lockScreenMode) noteLock(s)
          maybeAnnounce(s)
          ensureWork(s)
        }
      }
      return
    }
    if (s.view.muted || !s.connected) return
    s.activity++
    when (kind) {
      "Speech" -> {
        val active = value.getBoolean("active")
        if (active) {
          s.awaitingResponse = true
          s.proactive.userActivity(); s.userInputs++
        }
        update(s) { it.copy(speech = active) }
      }
      "Input" -> {
        val caption = LiveCaption(value.getString("itemId"), value.getString("text"), value.getBoolean("final"))
        val key = "${s.view.generation}:${caption.id}"
        if (key in s.seenInputs) return
        s.awaitingResponse = true
        update(s) { it.copy(input = caption) }
        if (caption.final && caption.text.isNotBlank()) {
          s.proactive.userActivity(); s.userInputs++
          s.afterInput = caption.id
          s.seenInputs.add(key)
          s.input = LiveInput(key, caption.text)
          remember(s, "user", caption.text)
        }
      }
      "Output" -> {
        val caption = LiveCaption(value.getString("responseId"), value.getString("text"), value.getBoolean("final"))
        update(s) { it.copy(output = caption) }
      }
      "Playback" -> {
        val id = value.getString("responseId")
        val state = value.getString("state")
        update(s) { it.copy(responseId = id, playback = state) }
        if (state == "stopped") {
          s.view.output?.takeIf { it.id == id && it.final }?.let { remember(s, "model", it.text) }
          if (!s.view.speech && (s.view.output == null || s.view.output?.id == id)) {
            s.awaitingResponse = false
            maybeAnnounce(s)
          }
        }
      }
      "ResponseDone" -> {
        if (!s.view.speech && value.getString("itemId") == s.view.input?.id) {
          s.awaitingResponse = false
        }
        maybeAnnounce(s)
      }
      "Tool" -> tool(s, value)
    }
    watchResponse(s)
  }

  /**
   * The provider stays silent for noise and may never answer a turn, so no Playback or
   * ResponseDone arrives. Once speech has ended and no provider event follows for a grace
   * period, stop waiting so held submits, corrections and task announcements can proceed.
   */
  private fun watchResponse(s: Session) {
    s.responseWatch?.cancel()
    s.responseWatch = null
    if (!s.awaitingResponse || s.view.speech || s.view.playback == "speaking") return
    val mark = s.activity
    s.responseWatch = scope.launch {
      delay(RESPONSE_GRACE_MS)
      if (session !== s || !s.view.open || !s.connected || s.activity != mark || !s.awaitingResponse ||
        s.view.speech || s.view.playback == "speaking") return@launch
      s.responseWatch = null
      s.awaitingResponse = false
      maybeAnnounce(s)
      ensureWork(s)
    }
  }

  private fun remember(s: Session, role: String, text: String) {
    if (text.isBlank() || text.length > 12_000) return
    s.history.addLast(role to text)
    while (s.history.size > 24 || s.history.sumOf { it.second.length } > 12_000) s.history.removeFirst()
  }

  private fun tool(s: Session, value: JSONObject) {
    val call = value.getString("callId")
    if (call.isBlank() || !s.calls.add("${s.view.generation}:$call")) return
    val item = value.getString("itemId")
    // The confirmed input stays usable for every call of its turn; repeats are refused below.
    val input = s.input?.takeIf { it.itemId == "${s.view.generation}:$item" }
    val action = value.getString("action")
    val toolText = value.optString("text").trim()
    // Live AI fully owns the structured delegated instruction for submit/correct/steer, falling back
    // to the confirmed spoken transcript only if the model omitted text.
    val delegatedText = toolText.ifBlank { input?.text.orEmpty() }
    val args = runCatching { JSONObject(value.optString("args", "{}")) }.getOrDefault(JSONObject())
    val requested = (args.opt("taskId") as? String)?.takeIf(String::isNotBlank)
    val videoSource = (args.opt("videoSource") as? String)?.takeIf(String::isNotBlank)
    val standbyMode = (args.opt("standbyMode") as? String)?.takeIf(String::isNotBlank)
    val owned = target(s, requested)
    val prior = s.command
    val textChecked = action in setOf("submit", "correct", "steer")
    when {
      input == null || s.view.speech || (textChecked && (delegatedText.isBlank() || delegatedText.length > AssistantSession.MAX_TEXT)) ||
        (!textChecked && input.text.length > AssistantSession.MAX_TEXT) ->
        toolReply(s, call, "notSent", "No confirmed user input belongs to this call.")
      // Keyguard Action Gate: nothing that acts on the phone or reads private data while it is locked.
      LiveVoiceAnswer.lockedGate(locked(), action, videoSource) != null -> {
        if (!s.view.lockScreenMode) update(s) { it.copy(lockScreenMode = true) }
        if (action == "status") toolReply(s, call, "status", lockedStatus(s))
        else toolReply(s, call, "blocked", UNLOCK_MESSAGE, "UNLOCK_REQUIRED")
      }
      action == "status" -> if (requested != null && owned == null)
        toolReply(s, call, "notSent", "No task of this Live Talk session has that taskId.")
      else handleLiveStatusTool(s, call, owned)
      action == "video" -> handleLiveVideoTool(s, call, videoSource)
      action == "standby" -> handleLiveStandbyTool(s, call, standbyMode)
      action == "mute" -> {
        toolReply(s, call, "applied", "Microphone paused.")
        scope.launch { delay(250); if (session === s && s.view.open) setMuted(true) }
      }
      action == "stop" -> {
        toolReply(s, call, "applied", "Ending Live Talk.")
        scope.launch { delay(300); if (session === s && s.view.open) close() }
      }
      action == "proactive" -> handleLiveProactiveTool(s, call, (args.opt("proactiveStyle") as? String)?.takeIf(String::isNotBlank))
      requested != null && owned == null -> toolReply(s, call, "notSent", "No task of this Live Talk session has that taskId.")
      action == "submit" && prior != null -> toolReply(s, call, "notSent", "Another voice request is still being sent. Try again after its receipt.")
      action == "submit" && s.task?.terminal == false && s.background.count { !it.terminal } >= MAX_TASKS - 1 ->
        toolReply(s, call, "notSent", "$MAX_TASKS tasks are already running. Wait for one to finish or cancel one.")
      action == "submit" && (s.background + listOfNotNull(s.task)).count { it.terminal && it.unreported } >= MAX_TASKS ->
        toolReply(s, call, "notSent", "$MAX_TASKS finished task results have not been reported yet. Let the user hear them " +
          "(or review them in their chats) before starting another task.", "RESULTS_PENDING")
      action in setOf("correct", "steer", "confirm") && owned == null -> toolReply(s, call, "notSent", "There is no owned task to change or answer.")
      action == "cancel" && (owned == null || !explicitCancel(input.text)) -> toolReply(s, call, "notSent", "Use Stop in chat to cancel the task.")
      action !in COMMANDS -> toolReply(s, call, "notSent", "Unsupported voice action.")
      // Deduplicate exact repeated calls for the same utterance.
      !s.inputActions.add("${input.itemId}\u0000$action\u0000${requested.orEmpty()}\u0000${args.optInt("optionIndex", -1)}\u0000${if (textChecked) delegatedText else ""}") ->
        toolReply(s, call, "notSent", "This exact request was already handled for this input.")
      else -> {
        if (prior != null) {
          prior.permit.valid = false
          toolReply(s, prior.callId, "notSent", "A newer user request superseded this one.")
        }
        val version = ++s.version
        val effectiveInput = if (textChecked) LiveInput(input.itemId, delegatedText) else input
        val additions = if (action == "correct" && prior?.action == "correct") prior.inputs + effectiveInput else listOf(effectiveInput)
        s.command = Command(call, action, additions, version, Permit(), if (action == "submit") null else owned, args)
        s.awaitingResponse = false
        when (action) {
          "submit" -> if (s.task?.terminal != false) showTask(s, null, "submitting")
          "confirm" -> Unit
          else -> if (owned === s.task) showTask(s, owned, if (action == "cancel") "cancelling" else "correcting")
        }
        ensureWork(s, immediate = true)
      }
    }
  }

  private fun ensureWork(s: Session, immediate: Boolean = false) {
    if (s.work?.isActive == true) {
      if (immediate) s.workWake?.complete(Unit)
      return
    }
    s.work = scope.launch {
      while (isActive && s.view.open) {
        val command = s.command
        try {
          if (command != null) process(s, command) else {
            val primary = observe(s)
            val others = observeBackground(s)
            if (!primary && !others && s.command == null) break
          }
        } catch (cancel: CancellationException) {
          throw cancel
        } catch (failure: Exception) {
          val code = (failure as? GatewayException)?.code ?: "GATEWAY_UNAVAILABLE"
          if (command != null && s.command === command && locked()) refuseLocked(s, command)
          else if (command != null && s.command === command && code !in RETRYABLE_REPLACEMENT) {
            s.command = null
            showTask(s, s.task, if (code == "LIVE_TASK_NEEDS_USER") "needs_user" else "blocked", code)
            if (current(s, command)) toolReply(s, command.callId, "notSent", "Continue in the original chat. ($code)")
          } else if (command == null && s.task != null) {
            showTask(s, s.task, "unverified", code)
          }
        }
        if (!s.view.open || s.command == null && s.task == null && s.background.isEmpty()) break
        val wake = kotlinx.coroutines.CompletableDeferred<Unit>()
        s.workWake = wake
        kotlinx.coroutines.withTimeoutOrNull(900) { wake.await() }
        if (s.workWake === wake) s.workWake = null
      }
    }
  }

  private fun current(s: Session, command: Command): Boolean =
    session === s && s.view.open && !s.view.muted && command.permit.valid && s.version == command.version

  private suspend fun process(s: Session, command: Command) {
    if (!current(s, command)) return
    // Keyguard Action Gate again after every wait: a request accepted while unlocked never runs locked.
    if (locked()) return refuseLocked(s, command)
    if (s.view.speech || s.awaitingResponse || !s.connected) return
    val old = command.target ?: s.task
    when (command.action) {
      "submit" -> submit(s, command, command.inputs)
      "correct", "cancel", "steer", "confirm" -> {
        old ?: return
        // Receipt lookup is read-only. An unknown publication is never sent a second time.
        val receipt = old.receipt?.takeUnless { it.pending } ?: delivery.reconcile(old.request).also { old.receipt = it }
        if (!current(s, command)) return
        val id = receipt.taskId ?: throw GatewayException("LIVE_TASK_UNCONFIRMED", "The prior request has no verified task")
        if (s.view.speech || s.awaitingResponse) return
        if (command.action == "confirm") return confirm(s, command, old)
        // A steer that already asked to replace a queued task keeps waiting for that cancellation and then
        // sends the changed request; it must not settle as "already finished" when the cancellation lands.
        if (command.action == "steer" && !old.replacementRequested && steer(s, command, old, id)) return
        if (command.action == "cancel") {
          val permit = s.permit
          val status = delivery.task("live/task-cancel", old.request, id) { permit.valid && command.permit.valid && !locked() }
          if (current(s, command)) {
            s.command = null
            if (status.optBoolean("terminal")) {
              toolReply(s, command.callId, "unchanged", "The Agent task already finished. Report only its actual outcome.")
            } else {
              showTask(s, old, "cancelling")
              toolReply(s, command.callId, "cancellationRequested", "Wait for task status before saying it was cancelled.")
            }
          }
          return
        }
        val status = delivery.task("live/task-read", old.request, id)
        if (!current(s, command) || s.view.speech || s.awaitingResponse) return
        if (status.optBoolean("needsUser") || status.optString("state") == "needs_user")
          throw GatewayException("LIVE_TASK_NEEDS_USER", "Review the pending request in chat")
        val inputs = old.request.inputs + command.inputs
        if (inputs.sumOf { it.text.length } + inputs.size - 1 > AssistantSession.MAX_TEXT)
          throw GatewayException("INVALID_TEXT", "The corrected query exceeds the message limit")
        val replacement = if (old.replacementRequested) status else {
          val permit = s.permit
          delivery.task("live/task-replace", old.request, id) { permit.valid && command.permit.valid && !locked() }.also {
            old.replacementRequested = it.optBoolean("cancellationRequested") || it.optBoolean("terminal")
          }
        }
        // The replacement goes to the replaced task's own conversation, not to the session's.
        if (current(s, command) && replacement.optBoolean("terminal")) submit(s, command, inputs, old.request.threadId)
      }
    }
  }

  /** [thread] is the replaced task's conversation for a correction; null routes an independent request. */
  private suspend fun submit(s: Session, command: Command, inputs: List<LiveInput>, thread: String? = null) {
    // An independent request while any tracked task (the latest or one in the background) still runs
    // in the session's conversation gets its own conversation, so that running turn neither blocks it
    // (THREAD_BUSY) nor is replaced by it. Only the latest task's state is not enough: it may have
    // finished in its own conversation while an older one still runs in the session's.
    val parallel = command.action == "submit" && s.view.threadId != null &&
      (listOfNotNull(s.task) + s.background).any { !it.terminal && it.request.threadId == s.view.threadId }
    // A detached entry creates its conversation in parallel with the connection: wait for it instead
    // of creating a duplicate; if it failed, this request creates one.
    val pending = if (thread == null && !parallel && s.view.threadId == null) s.pendingThread else null
    val awaited = pending?.let { runCatching { it.await() }.getOrNull() }
    if (pending != null && !current(s, command)) return
    val id = thread ?: if (parallel) delivery.createThread() else s.view.threadId ?: awaited ?: delivery.createThread()
    if (!current(s, command)) return
    if (thread == null && !parallel && s.view.threadId == null) update(s) { it.copy(threadId = id) }
    if (s.view.speech || s.awaitingResponse) return
    val next = Task(LiveRequest(s.view.sessionId, id, command.callId, command.version, inputs))
    // A replaced task leaves the list; a still-running task that is not being replaced keeps running beside the new one.
    command.target?.let { s.background.remove(it) }
    // So does a finished task whose result the user has not heard yet (it finished while they spoke).
    s.task?.takeIf { it !== command.target && (!it.terminal || it.unreported) }?.let { previous ->
      s.background.add(previous)
      trimBackground(s)
    }
    s.task = next
    s.command = null
    showTask(s, next, "submitting")
    val permit = s.permit
    val screenshot = if (command.args.optBoolean("attachScreen")) snapshot(s) else null
    val receipt = try {
      delivery.submit(next.request, { permit.valid && command.permit.valid && !locked() }, screenshot)
    } catch (failure: GatewayException) {
      if (failure.code != "RECEIPT_SAVE_FAILED") throw failure
      LiveReceipt("deliveryUnknown", code = failure.code)
    }
    next.receipt = receipt
    next.state = receipt.state
    next.terminal = receipt.state == "notSent"
    if (session === s && s.view.open && next.request.version == s.version) {
      showTask(s, next, receipt.state, receipt.code)
    }
    if (receipt.state == "notSent" && locked()) {
      if (session === s && s.view.open && next.request.version == s.version) showTask(s, next, "blocked", "UNLOCK_REQUIRED")
      toolReply(s, command.callId, "blocked", UNLOCK_MESSAGE, "UNLOCK_REQUIRED")
      return
    }
    if (session === s && s.view.open && permit.valid && s.connected && !s.view.muted) {
      toolReply(s, command.callId, receipt.state, when {
        receipt.accepted -> "The Agent accepted the task (taskId ${receipt.taskId})${if (screenshot != null) " with the shared screen attached" else
          if (command.args.optBoolean("attachScreen")) " as text only; the screen could not be attached" else ""}. It has not finished."
        receipt.pending -> "Delivery has not been verified. Do not resubmit it."
        else -> "The Agent did not receive this request."
      })
    }
  }

  /**
   * Keeps at most MAX_TASKS - 1 older tasks by dropping finished tasks with nothing left to report.
   * Unreported results are never dropped: a new submit is refused while MAX_TASKS of them wait.
   */
  private fun trimBackground(s: Session) {
    while (s.background.size > MAX_TASKS - 1) {
      val done = s.background.indexOfFirst { it.terminal && !it.unreported }
      if (done < 0) return
      s.background.removeAt(done)
    }
  }

  private suspend fun observe(s: Session): Boolean {
    val task = s.task ?: return false
    val receipt = task.receipt?.takeUnless { it.pending } ?: delivery.reconcile(task.request).also { task.receipt = it }
    if (!s.view.open || session !== s || s.command != null || s.task !== task) return false
    // Every tracked task reports: a task stops reporting only by leaving tracking, which happens when a
    // correction replaces it or after its final outcome was announced. Commands in flight pause
    // observation (above) instead of disowning the task.
    if (!receipt.accepted) {
      task.terminal = receipt.state == "notSent"
      showTask(s, task, receipt.state, receipt.code)
      return receipt.pending
    }
    val id = receipt.taskId ?: return false
    if (!task.terminal) {
      val status = delivery.task("live/task-read", task.request, id)
      if (!s.view.open || session !== s || s.command != null || s.task !== task) return false
      val turn = (status.opt("turnId") as? String)?.takeIf(String::isNotBlank)
      if (task.turnId != null && turn != task.turnId) throw GatewayException("LIVE_TASK_MISMATCH", "The task turn changed")
      val state = if (status.optBoolean("needsUser")) "needs_user" else status.optString("state")
      val progress = (status.opt("progress") as? String)?.trim()?.take(400)?.takeIf(String::isNotBlank)
      task.turnId = turn
      task.terminal = status.optBoolean("terminal")
      task.state = state
      task.progress = if (task.terminal) null else progress
      task.pendingKey = pendingKey(status, state)
      task.result = when (task.state) {
        "needs_user" -> progress?.let { "The Agent needs your input: $it" }
          ?: "The Agent needs your input. Review the request in the original chat."
        "completed" -> if (!task.terminal) null else
          (status.opt("reply") as? String)?.trim()?.take(2_400)?.takeIf { turn != null && it.isNotBlank() }
            ?: "The Agent task completed."
        "failed" -> "The Agent task failed. See the original chat for details."
        "cancelled" -> "The Agent task was cancelled."
        else -> null
      }
    }
    showTask(s, task, task.state)
    noteProgress(s, task)
    maybeAnnounce(s)
    return !task.terminal || s.connected && !s.view.muted && task.unreported
  }

  /**
   * A PNG of the screen the user is sharing, for a task the model asked to see it. Only while the
   * screen is shared and unmasked; the engine and the gateway check the policy and lock state again.
   * Null means the message goes as plain text.
   */
  private suspend fun snapshot(s: Session): android.os.ParcelFileDescriptor? {
    val engine = s.engineId ?: return null
    val video = s.view.video
    if (video.source != "screen" || !video.active || video.masked || !s.connected) return null
    val waiter = kotlinx.coroutines.CompletableDeferred<android.os.ParcelFileDescriptor?>()
    val id = send(s, "audio.live.snapshot", JSONObject().put("sessionId", engine)) ?: return null
    s.snapshots[id] = waiter
    var file: android.os.ParcelFileDescriptor? = null
    try {
      file = kotlinx.coroutines.withTimeoutOrNull(SNAPSHOT_TIMEOUT_MS) { waiter.await() }
    } finally {
      // Timeout or cancellation: completing the waiter first makes a late descriptor bounce (and be
      // closed by the listener); one that already arrived but was not taken is closed here.
      s.snapshots.remove(id)
      if (!waiter.complete(null) && file == null) runCatching { waiter.getCompleted()?.close() }
    }
    return file
  }

  /** Video sharing: `screen`, `camera` or `none`. The engine reports the actual state as a Video event. */
  fun setVideo(source: String) {
    require(source in VIDEO_SOURCES)
    val s = session ?: return
    val engine = s.engineId ?: throw AssistantException("LIVE_CONNECTING", "Wait for Live Talk to connect")
    if (!s.connected || s.view.muted) throw AssistantException("LIVE_CONNECTING", "Resume Live Talk before sharing video")
    if (s.view.provider !in VIDEO_PROVIDERS) throw AssistantException("VIDEO_UNSUPPORTED", "The selected Live Talk provider does not support video")
    s.videoIntent = source
    if (source != "none") s.client?.promoteForeground(camera = source == "camera")
    // Reflect switching immediately so GUI and Agent see feedback without waiting for MediaCodec/Camera setup.
    update(s) { it.copy(video = LiveVideoView(source, active = false, masked = false, reason = null, phase = if (source == "none") "off" else "switching")) }
    s.videoId = send(s, "audio.live.video", JSONObject().put("sessionId", engine).put("source", source))
  }

  /**
   * Sends typed text to the active Live Talk provider (e.g. from Taku Agent or automated verification)
   * and returns once the Audio Engine accepted it; a refusal is thrown with the engine's code. In cold
   * standby the engine starts waking and refuses with `LIVE_CONNECTING`; the caller sends again once
   * `standbyState` is `active`.
   */
  suspend fun sendText(text: String) {
    val trimmed = text.trim()
    if (trimmed.isEmpty() || trimmed.length > MAX_LIVE_TEXT)
      throw AssistantException("INVALID_ARGUMENT", "text must contain 1..$MAX_LIVE_TEXT characters")
    val s = session?.takeIf { it.view.open } ?: throw AssistantException("SESSION_CHANGED", "Live Talk is not open")
    val engine = s.engineId ?: throw AssistantException("LIVE_CONNECTING", "Wait for Live Talk to connect")
    if (!s.connected || s.view.muted) throw AssistantException("LIVE_CONNECTING", "Resume Live Talk before sending text")
    val waiter = kotlinx.coroutines.CompletableDeferred<String?>()
    val id = send(s, "audio.live.text", JSONObject().put("sessionId", engine).put("text", trimmed))
      ?: throw AssistantException("ENGINE_UNAVAILABLE", "Taku Audio is not reachable")
    s.textReplies[id] = waiter
    val outcome = kotlinx.coroutines.withTimeoutOrNull(TEXT_REPLY_TIMEOUT_MS) { waiter.await() }
    s.textReplies.remove(id)
    if (!waiter.isCompleted) throw AssistantException("TIMEOUT", "Taku Audio did not confirm the text; check liveTalk before sending it again")
    if (outcome != null) throw AssistantException(outcome, when (outcome) {
      "LIVE_CONNECTING" -> "Live Talk is waking up or reconnecting; send the text again once standbyState is active"
      "SESSION_CHANGED" -> "Live Talk ended before the text was delivered"
      else -> "Taku Audio refused the text ($outcome)"
    })
  }

  /** Handles AI self-control `taku_agent(action="video")` through the same authoritative `setVideo` path. */
  private fun handleLiveVideoTool(s: Session, callId: String, videoSource: String?) {
    if (videoSource == null || videoSource !in VIDEO_SOURCES) {
      toolReply(s, callId, "notSent", "Specify videoSource as screen, camera, or none.")
      return
    }
    try {
      setVideo(videoSource)
    } catch (e: AssistantException) {
      toolReply(s, callId, "failed", e.message ?: "Could not switch video.", e.code)
      return
    }
    scope.launch {
      // Wait briefly for the engine's authoritative Video event (active / off / masked / error) so the receipt is truthful.
      val deadline = android.os.SystemClock.elapsedRealtime() + 2_200L
      while (session === s && s.view.open && s.connected && android.os.SystemClock.elapsedRealtime() < deadline) {
        val v = s.view.video
        val settled = when (videoSource) {
          "none" -> v.source == "none" && !v.active && v.phase != "switching"
          else -> (v.source == videoSource && (v.active || v.masked)) || v.phase == "error"
        }
        if (settled) break
        delay(80)
      }
      if (session !== s || !s.view.open || !s.connected) return@launch
      val v = s.view.video
      when {
        videoSource == "none" && v.source == "none" -> toolReply(s, callId, "applied", "Video sharing is now off.")
        v.source == videoSource && v.active -> toolReply(s, callId, "applied",
          if (videoSource == "camera") "Back camera is now active and streaming." else "Screen sharing is now active and streaming.")
        v.masked -> toolReply(s, callId, "masked", "Video is masked (${v.reason ?: "privacy"}).", v.reason)
        v.phase == "error" -> toolReply(s, callId, "failed", "Video could not start (${v.reason ?: "error"}).", v.reason)
        else -> toolReply(s, callId, "applied", "Switching video to $videoSource.")
      }
    }
  }

  /** Handles AI self-control `taku_agent(action="standby")` through the same authoritative `setStandby` path. */
  private fun handleLiveStandbyTool(s: Session, callId: String, standbyMode: String?) {
    if (standbyMode == null || standbyMode !in setOf("hot", "cold", "wake")) {
      toolReply(s, callId, "notSent", "Specify standbyMode as hot, cold, or wake.")
      return
    }
    // The engine answers this call itself, before the transition and with the state actually reached
    // (or COLD_UNAVAILABLE), so the receipt can neither wake the standby it confirms nor arrive after
    // cold standby closed the connection.
    try {
      setStandby(standbyMode, callId)
    } catch (e: AssistantException) {
      toolReply(s, callId, "failed", e.message ?: "Could not change standby mode.", e.code)
    }
  }

  /** Keeps MOSS-Live silently informed about actual screen/camera visibility without prompting speech. */
  private fun noteVideo(s: Session, video: LiveVideoView) {
    val engine = s.engineId ?: return
    if (!s.connected || s.view.muted || s.view.provider !in VIDEO_PROVIDERS || s.view.standby != "active") return
    if (video.phase == "switching" || video.reason == "STANDBY" || video.reason == "RECONNECTING") return
    val key = "${video.source}:${video.active}:${video.masked}:${video.phase}:${video.reason.orEmpty()}"
    if (s.lastNotedVideo == key) return
    s.lastNotedVideo = key
    val note = when {
      video.active && video.source == "screen" -> "Live video status: screen sharing is active."
      video.active && video.source == "camera" -> "Live video status: back camera is active."
      video.masked && video.reason == "FLAG_SECURE" -> "Live video status: screen is masked because the current app shows protected content (FLAG_SECURE)."
      video.masked -> "Live video status: video is masked (${video.reason ?: "privacy"})."
      video.phase == "paused" -> "Live video status: video is temporarily paused due to slow network (${video.reason ?: "NETWORK_THROTTLED"})."
      video.phase == "error" -> "Live video status: video failed (${video.reason ?: "error"})."
      else -> "Live video status: video sharing is off."
    }
    send(s, "audio.live.context", JSONObject().put("sessionId", engine).put("text", note))
  }

  /**
   * Background task progress (both state transitions and live execution steps) reaches the model
   * as silent context that never prompts it to speak, so a running task stays current without
   * interrupting the conversation. Only MOSS-Live supports it.
   */
  private fun noteProgress(s: Session, task: Task) {
    val engine = s.engineId ?: return
    if (!s.connected || s.view.muted || s.view.provider !in VIDEO_PROVIDERS) return
    // Cold standby is disconnected on purpose; progress is shared again after it wakes.
    if (s.view.standby == "cold_standby") return
    // The engine is reconnecting by itself: nothing reaches the model now. The next poll after it is
    // connected again sends what changed meanwhile.
    if (s.view.connection.phase in ENGINE_RECONNECT_PHASES) return
    val locked = s.view.lockScreenMode
    val before = ProgressNote(task, task.notedState, task.notedProgress, task.lastProgressNotedAt)
    val stateChanged = task.notedState != task.state
    val progress = task.progress?.takeIf { !task.terminal && !locked }
    val now = android.os.SystemClock.elapsedRealtime()
    val progressChanged = !stateChanged && progress != null && progress != task.notedProgress &&
      (task.lastProgressNotedAt == 0L || now - task.lastProgressNotedAt >= PROGRESS_NOTE_INTERVAL_MS)
    if (!stateChanged && !progressChanged) return
    if (stateChanged) task.notedState = task.state
    val idLabel = if (locked) "" else " (${task.receipt?.taskId ?: "current"})"
    val note = if (!locked && progress != null && (progressChanged || task.state == "running" || task.state == "needs_user")) {
      task.notedProgress = progress
      task.lastProgressNotedAt = now
      if (task.state == "needs_user") "Delegated Taku Agent task$idLabel needs user input: $progress"
      else "Delegated Taku Agent task$idLabel progress: $progress"
    } else {
      if (task.terminal) task.notedProgress = null
      val label = when (task.state) {
        "queued", "submitting" -> "is queued"
        "running" -> "is running"
        "needs_user" -> "is waiting for the user in the original chat"
        "completed" -> "has finished; its result will be reported separately"
        "failed" -> "has failed"
        "cancelled" -> "was cancelled"
        else -> return
      }
      "The delegated Taku Agent task$idLabel $label."
    }
    val id = send(s, "audio.live.context", JSONObject().put("sessionId", engine).put("text", note)) ?: return before.restore()
    s.progressNotes[id] = before.copy(sentState = task.notedState, sentProgress = task.notedProgress)
  }

  private fun showTask(s: Session, task: Task?, state: String, error: String? = null) {
    if (session !== s || !s.view.open) return
    val next = LiveTaskView(task?.request?.requestId, task?.receipt?.taskId, task?.turnId, state, s.version, error, task?.progress)
    val tasks = s.background.map { it.view() } + listOfNotNull(next.takeIf { task != null || state != "submitting" })
    if (s.view.task != next || s.view.tasks != tasks) update(s) { it.copy(task = next, tasks = tasks) }
  }

  private fun Task.view() = LiveTaskView(request.requestId, receipt?.taskId, turnId, state, request.version, progress = progress)

  private fun publishTasks(s: Session) {
    if (session !== s || !s.view.open) return
    val tasks = s.background.map { it.view() } + listOfNotNull(s.view.task)
    if (s.view.tasks != tasks) update(s) { it.copy(tasks = tasks) }
  }

  /** The session task a tool call names by [taskId], or the most recent task when it names none. */
  private fun target(s: Session, taskId: String?): Task? = when (taskId) {
    null -> s.task
    else -> (listOfNotNull(s.task) + s.background).firstOrNull { it.receipt?.taskId == taskId }
  }

  private fun refuseLocked(s: Session, command: Command) {
    if (s.command === command) s.command = null
    if (!s.view.lockScreenMode) update(s) { it.copy(lockScreenMode = true) }
    if (command.target === s.task || command.action == "submit") showTask(s, s.task, s.task?.state ?: "blocked", "UNLOCK_REQUIRED")
    toolReply(s, command.callId, "blocked", UNLOCK_MESSAGE, "UNLOCK_REQUIRED")
  }

  /** The pending request a waiting task asks about (`live/task-read` `pendingKey`); null when not waiting. */
  private fun pendingKey(status: JSONObject, state: String): String? =
    if (state != "needs_user") null else (status.opt("pendingKey") as? String)?.takeIf { it.isNotBlank() && it.length <= 128 }

  /** While locked, progress without task ids or details. */
  private fun lockedStatus(s: Session): String {
    val tasks = s.background + listOfNotNull(s.task)
    val running = tasks.count { !it.terminal }
    return LiveVoiceAnswer.lockedStatus(running, tasks.size - running)
  }

  /**
   * Follows the lock state (polled by Home). On a change the snapshot updates and the model learns
   * the restricted mode as silent context; after unlocking, results held back are announced.
   */
  fun refreshLock() {
    val s = session?.takeIf { it.view.open } ?: return
    val locked = locked()
    if (s.view.lockScreenMode == locked) return
    update(s) { it.copy(lockScreenMode = locked) }
    noteLock(s)
    if (!locked) maybeAnnounce(s)
  }

  private fun noteLock(s: Session) {
    val engine = s.engineId ?: return
    if (!s.connected || s.view.muted || s.view.provider !in VIDEO_PROVIDERS || s.view.standby == "cold_standby") return
    send(s, "audio.live.context", JSONObject().put("sessionId", engine).put("text", if (s.view.lockScreenMode)
      "The phone is now locked. Only talk and public information: do not delegate phone actions or private data, and do not read out task details; ask the user to unlock first."
      else "The phone is unlocked again. Normal delegation is available."))
  }

  /**
   * Authoritative status query for `taku_agent(action="status")`: refreshes active task(s) via
   * read-only `live/task-read` (bounded timeout) so the model receives up-to-the-moment steps and
   * full task results directly from the tool instead of guessing from screen video.
   */
  private fun handleLiveStatusTool(s: Session, callId: String, requested: Task?) {
    val tasks = if (requested != null) listOf(requested) else (s.background + listOfNotNull(s.task))
    val refreshable = tasks.filter { !it.terminal && it.receipt?.accepted == true && it.receipt?.taskId != null }
    if (refreshable.isEmpty()) {
      statusReply(s, callId, tasks, statusSummary(s, requested))
      return
    }
    // The reply answers this provider call on this connection only; a mute, reconnect or close in the
    // meantime ends the call, so nothing is sent or marked reported for it.
    val permit = s.permit
    val generation = s.view.generation
    scope.launch {
      kotlinx.coroutines.withTimeoutOrNull(STATUS_REFRESH_TIMEOUT_MS) {
        for (task in refreshable) {
          if (session !== s || !s.view.open || !s.connected || !permit.valid || locked()) break
          val id = task.receipt?.taskId ?: continue
          val status = runCatching { delivery.task("live/task-read", task.request, id) }.getOrNull() ?: continue
          if (session !== s || !s.view.open || locked()) break
          applyTaskRead(task, status, background = task !== s.task)
        }
      }
      if (session !== s || !s.view.open || !s.connected || !permit.valid || s.view.generation != generation) return@launch
      if (locked()) {
        if (!s.view.lockScreenMode) update(s) { it.copy(lockScreenMode = true) }
        toolReply(s, callId, "status", lockedStatus(s))
        return@launch
      }
      s.task?.let { showTask(s, it, it.state) }
      publishTasks(s)
      statusReply(s, callId, tasks, statusSummary(s, requested))
    }
  }

  /**
   * Sends a `status` reply. With MOSS-Live, finished results it carries are held from announcements
   * until the provider confirms the reply (see [StatusOffer]); other providers send no confirmation, so
   * their results are still announced afterwards.
   */
  private fun statusReply(s: Session, callId: String, tasks: List<Task>, summary: String) {
    val delivered = tasks.filter { it.terminal && !it.result.isNullOrBlank() && it.unreported }.map { it to it.outcomeKey }
    val id = toolReply(s, callId, "status", summary) ?: return
    if (delivered.isEmpty() || s.view.provider !in VIDEO_PROVIDERS) return
    val offer = StatusOffer(callId, delivered)
    for ((task, key) in delivered) task.statusOfferKey = key
    s.statusReplies[id] = offer
    s.statusCalls[callId] = offer
    scope.launch {
      delay(STATUS_CONFIRM_MS)
      if (session === s && s.statusCalls[callId] === offer) releaseStatusOffer(s, offer)
    }
  }

  /** The reply did not (or may not have) reached the model: its results become announceable again. */
  private fun releaseStatusOffer(s: Session, offer: StatusOffer) {
    if (s.statusCalls[offer.callId] === offer) s.statusCalls.remove(offer.callId)
    s.statusReplies.values.removeAll { it === offer }
    for ((task, key) in offer.delivered) if (task.statusOfferKey == key) task.statusOfferKey = null
    if (session === s && s.view.open) { maybeAnnounce(s); ensureWork(s) }
  }

  /** A mute, reconnect or close ends every pending provider call; their held results are released. */
  private fun clearStatusReplies(s: Session) {
    val offers = (s.statusCalls.values + s.statusReplies.values).distinct()
    s.statusCalls.clear(); s.statusReplies.clear()
    for (offer in offers) for ((task, key) in offer.delivered) if (task.statusOfferKey == key) task.statusOfferKey = null
  }

  private fun applyTaskRead(task: Task, status: JSONObject, background: Boolean) {
    val turn = (status.opt("turnId") as? String)?.takeIf(String::isNotBlank)
    if (!background && task.turnId != null && turn != task.turnId) return
    val state = if (status.optBoolean("needsUser")) "needs_user" else status.optString("state")
    val progress = (status.opt("progress") as? String)?.trim()?.take(400)?.takeIf(String::isNotBlank)
    task.turnId = turn ?: task.turnId
    task.terminal = status.optBoolean("terminal")
    task.state = state
    task.progress = if (task.terminal) null else progress
    task.pendingKey = pendingKey(status, state)
    task.result = when (task.state) {
      "needs_user" -> progress?.let { if (background) "A background Agent task needs your input: $it" else "The Agent needs your input: $it" }
        ?: if (background) "A background Agent task needs your input. Review it in its chat."
        else "The Agent needs your input. Review the request in the original chat."
      "completed" -> if (!task.terminal) null else
        (status.opt("reply") as? String)?.trim()?.take(2_400)?.takeIf { turn != null && it.isNotBlank() }
          ?: if (background) "A background Agent task completed." else "The Agent task completed."
      "failed" -> if (background) "A background Agent task failed. See its chat for details."
        else "The Agent task failed. See the original chat for details."
      "cancelled" -> if (background) "A background Agent task was cancelled." else "The Agent task was cancelled."
      else -> null
    }
  }

  /** Authoritative progress and result summary for the model, returned directly by `status`. */
  private fun statusSummary(s: Session, requested: Task? = null): String {
    val tasks = if (requested != null) listOf(requested) else (s.background + listOfNotNull(s.task))
    if (tasks.isEmpty()) return "No task has been delegated in this Live Talk session."
    // A single task's status carries its whole stored result (at most 2,400 characters); a summary of
    // several tasks stays short, and the model asks for one taskId to get that task's full result.
    val perTaskLimit = if (tasks.size == 1) 2_400 else 600
    return tasks.joinToString("; ", "Tasks: ") { task ->
      val id = task.receipt?.taskId ?: "unconfirmed"
      val state = task.state.replace('_', ' ')
      val detail = when {
        !task.terminal && !task.progress.isNullOrBlank() -> " — live progress: ${task.progress}"
        task.terminal && !task.result.isNullOrBlank() -> " — result: ${task.result!!.take(perTaskLimit)}"
        else -> ""
      }
      "$id is $state$detail"
    }.take(3_600) + ". Report only these observed states, progress, and results."
  }

  /** Polls older tasks that still run beside the newest one; returns whether any still needs work. */
  private suspend fun observeBackground(s: Session): Boolean {
    var pending = false
    for (task in s.background.toList()) {
      if (!s.view.open || session !== s || s.command != null) return pending
      val id = task.receipt?.taskId
      if (!task.terminal && id != null) {
        val status = try { delivery.task("live/task-read", task.request, id) } catch (failure: GatewayException) { pending = true; continue }
        applyTaskRead(task, status, background = true)
        noteProgress(s, task)
      }
      if (!task.terminal || task.unreported) pending = true
      else s.background.remove(task)
    }
    publishTasks(s)
    maybeAnnounce(s)
    return pending
  }

  /**
   * Steers the running turn when it is known. Returns false for a task still queued without a turn,
   * which takes the correction path (replacement of a read-only query) instead.
   */
  private suspend fun steer(s: Session, command: Command, task: Task, taskId: String): Boolean {
    val status = delivery.task("live/task-read", task.request, taskId)
    if (!current(s, command)) return true
    if (status.optBoolean("needsUser") || status.optString("state") == "needs_user")
      throw GatewayException("LIVE_TASK_NEEDS_USER", "Review the pending request in chat")
    if (status.optBoolean("terminal")) {
      s.command = null
      toolReply(s, command.callId, "unchanged", "The Agent task already finished (${status.optString("state")}). Report only its actual outcome; submit a new task if needed.")
      return true
    }
    val turn = (status.opt("turnId") as? String)?.takeIf(String::isNotBlank) ?: return false
    val text = command.inputs.joinToString("\n", transform = LiveInput::text)
    val permit = s.permit
    val receipt = delivery.steer(task.request.threadId, turn, text) { permit.valid && command.permit.valid && !locked() }
    if (!current(s, command)) return true
    s.command = null
    val state = receipt.optString("state").ifBlank { "deliveryUnknown" }
    if (task === s.task) showTask(s, task, task.state)
    toolReply(s, command.callId, state, when (state) {
      "accepted" -> "The running task received the change. It has not finished."
      "queued" -> "The task's turn had ended, so the change was queued as its next request."
      "notSent" -> "The change was not delivered (${receipt.optString("code")})."
      else -> "Delivery of the change is unverified. Do not repeat it."
    })
    return true
  }

  /**
   * Relays a spoken answer to the task's pending question. Only a choice among `phone/askUser`
   * options and the explicit cancellation of a `phone/confirmAction` can be given by voice; any other
   * confirmation, approval or secret answer must be given on screen.
   */
  private suspend fun confirm(s: Session, command: Command, task: Task) {
    val request = delivery.pendingRequest(task.request.threadId, task.turnId)
    if (!current(s, command)) return
    val permit = s.permit
    // The command stays owned until the answer has gone through: a lock in between makes
    // delivery.answer throw, and ensureWork then still replies UNLOCK_REQUIRED for this command.
    LiveVoiceAnswer.confirmStep(request?.optString("method")?.ifEmpty { null }, request?.optString("key"),
      request?.optJSONObject("params")?.optJSONObject("arguments") ?: JSONObject(), command.args.opt("optionIndex") as? Int,
      command.inputs.joinToString(" ", transform = LiveInput::text),
      answer = { key, response -> delivery.answer(task.request.threadId, key, response) { permit.valid && command.permit.valid && !locked() } },
      settle = { state, message ->
        if (s.command === command) s.command = null
        if (current(s, command)) toolReply(s, command.callId, state, message)
      })
  }

  private fun maybeAnnounce(s: Session) {
    val engine = s.engineId ?: return
    if (session !== s || !s.connected || s.view.muted || s.view.speech || s.awaitingResponse || s.view.playback == "speaking" ||
      s.command != null || s.announcement != null) return
    // The session's own task first; then a background task's outcome, each announced once.
    val locked = locked()
    if (s.view.lockScreenMode != locked) update(s) { it.copy(lockScreenMode = locked) }
    // Do Not Disturb or full silent mode only suppresses unsolicited wake-ups while locked in cold
    // standby. An unlocked Live Talk conversation (including vibrate mode and hot standby) always
    // speaks completion reports for tasks the user delegated.
    if (s.view.standby == "cold_standby" && locked && quietMode()) return
    fun due(task: Task) = task.unreported && task.statusOfferKey != task.outcomeKey && (!locked || task.lockedNoticeKey != task.outcomeKey)
    // A background task is announced when it finishes or asks the user something; its ordinary steps stay silent context.
    val task = s.task?.takeIf { due(it) }
      ?: s.background.firstOrNull { (it.terminal || it.state == "needs_user") && due(it) } ?: return
    // While locked only a notice without the task's content is spoken; the result follows after unlock.
    val result = if (locked) (if (task.state == "needs_user") LOCKED_QUESTION_NOTICE else LOCKED_NOTICE) else task.result ?: return
    val offerId = UUID.randomUUID().toString()
    val ipcId = send(s, "audio.live.result", JSONObject().put("sessionId", engine).put("offerId", offerId)
      .put("afterInput", s.afterInput).put("text", result)) ?: return
    s.announcement = Announcement(offerId, ipcId, task, task.outcomeKey, private = !locked)
  }

  private fun quietMode(): Boolean {
    val notifications = context.getSystemService(android.app.NotificationManager::class.java)
    val audio = context.getSystemService(android.media.AudioManager::class.java)
    return notifications?.currentInterruptionFilter.let { it != null && it != android.app.NotificationManager.INTERRUPTION_FILTER_ALL } ||
      audio?.ringerMode == android.media.AudioManager.RINGER_MODE_SILENT
  }

  /** Locked or screen off, as the system reports it; the delegation gate and announcements follow it. */
  private fun locked(): Boolean = !org.agentos.agent.home.ScreenState.usable(context)

  /** `hot` or `cold` enters that standby now; `wake` returns to the conversation. [callId] is the model's tool call it answers. */
  fun setStandby(mode: String, callId: String? = null) {
    require(mode in setOf("hot", "cold", "wake"))
    val s = session ?: return
    val engine = s.engineId ?: throw AssistantException("LIVE_CONNECTING", "Wait for Live Talk to connect")
    if (s.view.muted) throw AssistantException("MIC_MUTED", "Resume the microphone first")
    val id = send(s, "audio.live.standby", JSONObject().put("sessionId", engine).put("mode", mode).apply { callId?.let { put("callId", it) } })
    if (id != null && callId != null) s.standbyCalls[id] = callId
  }

  private fun toolReply(s: Session, callId: String, state: String, message: String, code: String? = null): String? {
    val engine = s.engineId ?: return null
    if (!s.connected || s.view.muted) return null
    val result = JSONObject().put("state", state).put("message", message).apply { code?.let { put("code", it) } }
    return send(s, "audio.live.tool", JSONObject().put("sessionId", engine).put("callId", callId).put("result", result.toString()))
  }

  private fun explicitCancel(text: String): Boolean = LiveVoiceAnswer.explicitCancel(text)

  companion object {
    val VIDEO_SOURCES = setOf("none", "screen", "camera")
    /** Providers whose engine driver accepts video and silent context. */
    private val VIDEO_PROVIDERS = setOf("moss-live")
    /** Connection phases during which an engine-side reconnect is still in progress. */
    private val ENGINE_RECONNECT_PHASES = setOf("connecting", "handshaking", "reconnecting")
    /** Providers whose Audio Engine driver reconnects by itself; Live Talk only shows its state. */
    private val ENGINE_RECONNECT_PROVIDERS = setOf("moss-live")
    const val DISCLOSURE = "Live Talk sends microphone audio, conversation context, and task details for spoken replies to the provider selected in Taku Audio (MOSS-Live, Grok Voice via fal, or Google Gemini Live)."
    private const val RESPONSE_GRACE_MS = 8_000L
    private val COMMANDS = setOf("submit", "correct", "steer", "cancel", "confirm")
    /** Tasks one Live Talk session tracks at once, including the newest. */
    const val MAX_TASKS = 8
    /** All Live Talk may say about a finished task while the phone is locked. */
    const val UNLOCK_MESSAGE = "This action requires unlocking the phone. Ask the user to unlock it; then repeat the request."
    const val LOCKED_NOTICE = "A background task has finished. Unlock your phone to see the details."
    const val LOCKED_QUESTION_NOTICE = "A task needs your input. Unlock your phone to answer it."
    private const val PROGRESS_NOTE_INTERVAL_MS = 2_000L
    private const val STATUS_REFRESH_TIMEOUT_MS = 2_500L
    private const val SNAPSHOT_TIMEOUT_MS = 2_500L
    private const val MAX_AUTO_RECONNECT = 3
    /** How long a prewarmed engine connection waits to be adopted before it is closed. */
    private const val SPARE_IDLE_MS = 15_000L
    /** How long a `status` reply's results wait for the provider's confirmation before they are announced anyway. */
    private const val STATUS_CONFIRM_MS = 10_000L
    /** A connection that stays up this long restores the conversation's automatic reconnect budget. */
    private const val STABLE_CONNECTION_MS = 60_000L
    /** Typed text Live Talk accepts; the Audio Engine's `audio.live.text` limit. */
    const val MAX_LIVE_TEXT = 12_000
    private const val TEXT_REPLY_TIMEOUT_MS = 5_000L
    private val AUTO_RETRY_ERRORS = setOf("NETWORK_FAILED", "PROVIDER_DISCONNECTED", "SESSION_EXPIRED", "CONNECT_TIMEOUT")
    private val CONNECTION_ERRORS = setOf("NETWORK_FAILED", "ENGINE_UNAVAILABLE", "QUEUE_BACKLOG", "CONNECT_TIMEOUT", "PROVIDER_DISCONNECTED", "SESSION_EXPIRED")
    private val RETRYABLE_REPLACEMENT = setOf("LIVE_TASK_STARTING", "GATEWAY_UNAVAILABLE", "RUNTIME_UNAVAILABLE")
  }
}
