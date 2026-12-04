package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.audio.AudioClient
import org.agentos.agent.home.ScreenState
import org.json.JSONObject

fun main() {
  fun settings(enabled: Boolean = true, audio: Boolean = true, wake: Boolean = true, configured: Boolean = true) =
    JSONObject().put("enabled", enabled).put("audioEnabled", audio).put("live", JSONObject()
      .put("configured", configured).put("standby", JSONObject().put("lockScreenWakeEnabled", wake)))
  check(SystemLivePolicy.failure(settings(), false) == null)
  check(SystemLivePolicy.failure(settings(), true) == null)
  check(SystemLivePolicy.failure(settings(wake = false), true) == "DEVICE_LOCKED")
  check(SystemLivePolicy.failure(settings(wake = false), false) == null)
  for (locked in listOf(false, true)) {
    check(SystemLivePolicy.failure(settings(enabled = false), locked) == "POLICY_DISABLED")
    check(SystemLivePolicy.failure(settings(audio = false), locked) == "POLICY_DISABLED")
    check(SystemLivePolicy.failure(settings(configured = false), locked) == "PROVIDER_NOT_CONFIGURED")
  }
  println("PASS system Live admission: unlocked, locked opt-in/out, AI/audio policy and missing provider")
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val talk = LiveTalk(Context(), scope, LiveTalkDelivery(), {}, {})
  try {
    // Use the same toggle dispatch as AssistantSession, with its start/stop boundaries.
    fun toggle() = talk.toggleEntry(start = { talk.close(); talk.begin(null) }, stop = talk::close)
    for (code in listOf("DEVICE_LOCKED", "PROVIDER_NOT_CONFIGURED", "CONFIG_UNAVAILABLE", "NETWORK_FAILED")) {
      talk.close()
      toggle()
      val failedId = talk.snapshot!!.sessionId
      talk.failHandoff(code)
      check(talk.snapshot!!.open && talk.snapshot!!.lifecycle in setOf("failed", "disconnected"))
      toggle()
      check(talk.snapshot!!.sessionId != failedId && talk.snapshot!!.lifecycle == "connecting")
      val retryId = talk.snapshot!!.sessionId
      toggle()
      check(talk.snapshot!!.sessionId == retryId && talk.snapshot!!.lifecycle == "closed")
    }
    println("PASS power toggle: admission/connection failure retries immediately with a new session; pending retry stops")

    ScreenState.isUsable = true
    talk.begin(null)
    talk.bindHandoff("fresh-thread")
    talk.connect(talk.snapshot!!.sessionId)
    val first = AudioClient.latest
    first.listener.connected()
    val request = first.calls.single { it.method == "audio.session.open" }
    check(request.params.getJSONArray("history").length() == 0)
    check(!request.params.has("video")) // Selected provider applies the existing unlocked screen default.
    talk.connect(talk.snapshot!!.sessionId)
    check(AudioClient.latest === first) // No second connection while pending.
    toggle()
    check(talk.snapshot!!.lifecycle == "closed")
    first.listener.connected()
    check(first.calls.count { it.method == "audio.session.open" } == 1)
    check(talk.snapshot!!.lifecycle == "closed")
    println("PASS detached connect/stop: fresh destination, no history, duplicate connect and late callback cannot reopen")

    ScreenState.isUsable = false
    talk.begin(null)
    talk.connect(talk.snapshot!!.sessionId, audioOnly = true)
    val locked = AudioClient.latest
    locked.listener.connected()
    val lockedRequest = locked.calls.single { it.method == "audio.session.open" }
    check(lockedRequest.params.getString("video") == "none")
    check(lockedRequest.params.getJSONArray("history").length() == 0)
    check(talk.snapshot!!.lockScreenMode)
    locked.listener.event(JSONObject().put("type", "response").put("id", lockedRequest.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", "gemini-live")).toString())
    locked.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine")
      .put("kind", "Live").put("live", JSONObject().put("kind", "Mic").put("muted", false))).toString())
    check(talk.snapshot!!.lifecycle == "active")
    // Live Talk's own reconnect (providers without engine-side reconnect; MOSS-Live retries in the engine).
    AudioClient.promotionAllowed = false
    locked.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine")
      .put("kind", "Closed").put("reason", "NETWORK_FAILED")).toString())
    check(talk.snapshot!!.connection.phase == "reconnecting")
    // Let the actual backoff job call connect (do not manually simulate reconnection).
    runBlocking { withTimeout(5000) { while (AudioClient.latest === locked) delay(10) } }
    val replacement = AudioClient.latest
    check(replacement.connectCalls == 1 && talk.snapshot!!.generation == 2L)
    replacement.listener.connected()
    val reopened = replacement.calls.single { it.method == "audio.session.open" }
    check(reopened.params.getString("video") == "none")
    check(talk.snapshot!!.lifecycle == "connecting" && talk.snapshot!!.error != "FOREGROUND_REQUIRED")
    replacement.listener.event(JSONObject().put("type", "response").put("id", reopened.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", "gemini-live")).toString())
    replacement.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine")
      .put("kind", "Live").put("live", JSONObject().put("kind", "Mic").put("muted", false))).toString())
    check(talk.snapshot!!.lifecycle == "active" && talk.snapshot!!.lockScreenMode)
    AudioClient.promotionAllowed = true
    println("PASS locked automatic reconnect: rejected re-promotion still binds/opens audio-only and returns active")
    ScreenState.isUsable = true
    talk.refreshLock()
    check(!talk.snapshot!!.lockScreenMode)
    toggle()
    check(talk.snapshot!!.lifecycle == "closed")
    println("PASS locked fresh Live: no history/video, D3 state follows unlock")

    AudioClient.promotionAllowed = false
    talk.begin(null)
    talk.connect(talk.snapshot!!.sessionId)
    check(talk.snapshot!!.lifecycle == "failed" && talk.snapshot!!.error == "FOREGROUND_REQUIRED")
    check(AudioClient.latest.connectCalls == 0)
    check(AudioClient.latest.calls.none { it.method == "audio.session.open" })
    println("PASS denied foreground promotion fails visibly before an audio session is opened")
  } finally { talk.close(); scope.cancel(); AudioClient.promotionAllowed = true; ScreenState.isUsable = true }
}
