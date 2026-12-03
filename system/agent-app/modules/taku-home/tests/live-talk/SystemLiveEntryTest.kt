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
    talk.close()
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
    ScreenState.isUsable = true
    talk.refreshLock()
    check(!talk.snapshot!!.lockScreenMode)
    talk.close()
    println("PASS locked fresh Live: no history/video, D3 state follows unlock")

    AudioClient.promotionAllowed = false
    talk.begin(null)
    talk.connect(talk.snapshot!!.sessionId)
    check(talk.snapshot!!.lifecycle == "failed" && talk.snapshot!!.error == "FOREGROUND_REQUIRED")
    check(AudioClient.latest.calls.none { it.method == "audio.session.open" })
    println("PASS denied foreground promotion fails visibly before an audio session is opened")
  } finally { talk.close(); scope.cancel(); AudioClient.promotionAllowed = true; ScreenState.isUsable = true }
}
