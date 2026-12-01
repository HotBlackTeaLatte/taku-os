// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant
import android.content.Context
import android.os.SystemClock
import org.agentos.audio.AudioClient
import kotlinx.coroutines.*
import org.json.JSONObject

private fun live(client: AudioClient, value: JSONObject) {
  client.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine")
    .put("kind", "Live").put("live", value)).toString())
}
private fun closed(client: AudioClient, reason: String) {
  client.listener.event(JSONObject().put("type", "event").put("data", JSONObject()
    .put("sessionId", "engine").put("kind", "Closed").put("reason", reason)).toString())
}
private fun respond(client: AudioClient, id: String, ok: Boolean, code: String? = null, result: JSONObject = JSONObject()) {
  client.listener.event(JSONObject().put("type", "response").put("id", id).put("ok", ok).apply {
    if (ok) put("result", result) else put("error", JSONObject().put("code", code))
  }.toString())
}
/** Opens the engine session as Taku Audio would and returns the open request. */
private fun open(talk: LiveTalk): AudioClient.Call {
  talk.connect(talk.snapshot!!.sessionId)
  val client = AudioClient.latest
  client.listener.connected()
  val request = client.calls.last { it.method == "audio.session.open" }
  respond(client, request.id, true, result = JSONObject().put("sessionId", "engine").put("profileId", "moss-live"))
  live(client, JSONObject().put("kind", "Mic").put("muted", false))
  return request
}

/**
 * Host regression for LiveTalk's reconnect budget, video intent across reconnects, model standby
 * receipts and live-text replies (CON-373 review R1). Audio Engine IPC and Android are fakes.
 */
fun main() {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val talk = LiveTalk(Context(), scope, LiveTalkDelivery(), {}, {})

  // M2: quick handshake-then-drop cycles share one budget and end in an actionable terminal state.
  talk.begin(null)
  open(talk)
  val attempts = mutableListOf<Int>()
  while (true) {
    closed(AudioClient.latest, "NETWORK_FAILED")
    if (talk.snapshot!!.lifecycle != "connecting") break
    attempts.add(talk.snapshot!!.connection.attempt)
    check(talk.snapshot!!.connection.phase == "reconnecting")
    open(talk)
    check(talk.snapshot!!.connection.phase == "connected")
  }
  check(attempts == listOf(1, 2, 3)) { "attempts $attempts" }
  check(talk.snapshot!!.lifecycle == "disconnected" && talk.snapshot!!.error == "NETWORK_FAILED")
  println("PASS M2: handshake-then-drop cycles => attempts=$attempts, then disconnected/NETWORK_FAILED")
  // A user's reconnect restores the budget; a connection stable for 60 s restores it too.
  talk.begin(null)
  open(talk)
  closed(AudioClient.latest, "NETWORK_FAILED"); check(talk.snapshot!!.connection.attempt == 1)
  open(talk)
  closed(AudioClient.latest, "NETWORK_FAILED"); check(talk.snapshot!!.connection.attempt == 2)
  open(talk)
  SystemClock.now += 61_000L
  closed(AudioClient.latest, "NETWORK_FAILED"); check(talk.snapshot!!.connection.attempt == 1) { "stable reset ${talk.snapshot!!.connection}" }
  open(talk)
  closed(AudioClient.latest, "PROVIDER_BILLING"); check(talk.snapshot!!.lifecycle == "failed" && talk.snapshot!!.connection.attempt == 1)
  println("PASS M2: manual reconnect and a 60 s stable connection restore the budget; billing never retries")

  // M3: the user's video choice reaches the replacement engine session before capture starts.
  talk.begin(null)
  val first = open(talk)
  check(!first.params.has("video")) { "a new conversation uses the engine default" }
  talk.setVideo("none")
  closed(AudioClient.latest, "NETWORK_FAILED")
  val again = open(talk)
  check(again.params.optString("video") == "none") { again.params.toString() }
  talk.setVideo("camera")
  closed(AudioClient.latest, "PROVIDER_DISCONNECTED")
  check(open(talk).params.optString("video") == "camera")
  println("PASS M3: none and camera choices are sent with the replacement audio.session.open")

  // M1: the model's standby request carries its call; the engine answers it. A refusal is answered here.
  live(AudioClient.latest, JSONObject().put("kind", "Input").put("itemId", "i1").put("text", "go to standby").put("final", true))
  live(AudioClient.latest, JSONObject().put("kind", "Tool").put("callId", "sb-1").put("itemId", "i1").put("action", "standby")
    .put("text", "").put("args", JSONObject().put("standbyMode", "hot").toString()))
  val standby = AudioClient.latest.calls.last()
  check(standby.method == "audio.live.standby" && standby.params.getString("callId") == "sb-1" && standby.params.getString("mode") == "hot")
  check(AudioClient.latest.calls.none { it.method == "audio.live.tool" && it.params.optString("callId") == "sb-1" }) { "LiveTalk must not send a second receipt" }
  respond(AudioClient.latest, standby.id, false, "REQUEST_CONFLICT")
  val refusal = AudioClient.latest.calls.last()
  check(refusal.method == "audio.live.tool" && refusal.params.getString("callId") == "sb-1" && refusal.params.getString("result").contains("failed"))
  println("PASS M1: standby tool request carries callId, no LiveTalk receipt; an engine refusal is answered as failed")

  // m1: 12,000-character bound, the engine's actual reply, and cold standby's LIVE_CONNECTING.
  suspend fun attempt(text: String): String = try { talk.sendText(text); "ok" } catch (e: AssistantException) { e.code }
  fun sendAndReply(text: String, ok: Boolean, code: String? = null): String {
    var outcome = "pending"
    val before = AudioClient.latest.calls.size
    scope.launch { outcome = attempt(text) }
    if (outcome != "pending") return outcome
    val request = AudioClient.latest.calls.drop(before).single { it.method == "audio.live.text" }
    respond(AudioClient.latest, request.id, ok, code)
    return outcome
  }
  check(sendAndReply("x".repeat(12_001), true) == "INVALID_ARGUMENT")
  check(sendAndReply("x".repeat(16_000), true) == "INVALID_ARGUMENT")
  check(sendAndReply("x".repeat(12_000), true) == "ok")
  check(sendAndReply("hello", false, "INVALID_PARAMS") == "INVALID_PARAMS")
  check(sendAndReply("hello", false, "LIVE_CONNECTING") == "LIVE_CONNECTING")
  var pending = "pending"
  scope.launch { pending = attempt("bye") }
  talk.close()
  check(pending == "SESSION_CHANGED") { pending }
  println("PASS m1: 12,000 accepted / 12,001 and 16,000 refused; engine INVALID_PARAMS and LIVE_CONNECTING reach the caller; close fails pending text")
  scope.cancel()
  println("PASS LiveTalkTest: retry budget, video intent on reconnect, standby receipts, live-text replies")
}
