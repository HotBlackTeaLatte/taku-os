// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.audio.AudioClient
import org.json.JSONObject
import kotlin.coroutines.*
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

private fun Any.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
private suspend fun LiveTalk.step(name: String) = suspendCoroutine<Any?> { continuation ->
  try {
    val method = javaClass.declaredMethods.single { it.name == name && it.parameterCount == 2 }
    val result = method.apply { isAccessible = true }.invoke(this, field("session")!!, continuation)
    if (result !== COROUTINE_SUSPENDED) continuation.resume(result)
  } catch (failure: java.lang.reflect.InvocationTargetException) { continuation.resumeWithException(failure.targetException) }
}
private fun event(value: JSONObject) {
  AudioClient.latest.listener.event(JSONObject().put("type", "event").put("data", JSONObject()
    .put("sessionId", "engine").put("kind", "Live").put("live", value)).toString())
}
private fun phase(name: String) = event(JSONObject().put("kind", "Connection").put("phase", name))
private fun status(id: String, progress: String) = JSONObject().put("taskId", id).put("turnId", "turn-$id").put("state", "running")
  .put("terminal", false).put("needsUser", false).put("progress", progress).put("reply", "")
private fun notes() = AudioClient.latest.calls.filter { it.method == "audio.live.context" }
private fun refuse(call: AudioClient.Call) = AudioClient.latest.listener.event(JSONObject().put("type", "response").put("id", call.id)
  .put("ok", false).put("error", JSONObject().put("code", "LIVE_CONNECTING")).toString())

private class ReconnectFixture {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val delivery = LiveTalkDelivery()
  val states = mutableMapOf<String, JSONObject>()
  val talk = LiveTalk(Context(), scope, delivery, {}, {})
  init {
    android.media.AudioManager.currentMode = android.media.AudioManager.RINGER_MODE_VIBRATE
    org.agentos.agent.home.ScreenState.isUsable = true
    delivery.onSubmit = { val id = "t-${delivery.submitted.size}"; states[id] = status(id, "Searching coffee shops"); LiveReceipt("accepted", id) }
    delivery.onTask = { _, _, id -> states.getValue(id) }
    talk.begin(null); talk.connect(talk.snapshot!!.sessionId)
    val client = AudioClient.latest
    client.listener.connected()
    val call = client.calls.last { it.method == "audio.session.open" }
    client.listener.event(JSONObject().put("type", "response").put("id", call.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", "moss-live")).toString())
    event(JSONObject().put("kind", "Mic").put("muted", false))
  }
  fun submit(item: String) {
    event(JSONObject().put("kind", "Input").put("itemId", item).put("text", "Find coffee shops").put("final", true))
    event(JSONObject().put("kind", "Tool").put("callId", "submit-$item").put("itemId", item).put("action", "submit")
      .put("text", "Find three nearby quiet coffee shops").put("args", "{}"))
  }
  fun close() { talk.close(); scope.cancel() }
}

/**
 * CON-477 R1-M3: task progress that changes while MOSS-Live reconnects inside the Audio Engine still
 * reaches the model once it is connected again, for the current task and for a background task.
 */
fun main() = runBlocking {
  for (background in listOf(false, true)) {
    val label = if (background) "background" else "current"
    val f = ReconnectFixture()
    try {
      f.submit("a")
      if (background) { f.talk.step("observe"); f.submit("b") } // a moves to the background
      val observe = if (background) "observeBackground" else "observe"
      f.talk.step(observe)
      check(notes().any { it.params.getString("text").contains("Searching coffee shops") }) { "$label: first progress noted" }

      // The engine reports reconnecting: progress that changes now is not sent (it would be refused).
      phase("reconnecting")
      android.os.SystemClock.now += 20_000
      f.states["t-1"] = status("t-1", "Comparing reviews")
      val before = notes().size
      f.talk.step(observe)
      phase("handshaking"); f.talk.step(observe)
      check(notes().size == before) { "$label: nothing is sent while the engine reconnects" }
      // Connected again: the unchanged latest progress is sent once.
      event(JSONObject().put("kind", "Mic").put("muted", false)); phase("connected")
      f.talk.step(observe)
      check(notes().drop(before).count { it.params.getString("text").contains("Comparing reviews") } == 1) { "$label: resent once after reconnect" }
      android.os.SystemClock.now += 20_000
      f.talk.step(observe)
      check(notes().drop(before).count { it.params.getString("text").contains("Comparing reviews") } == 1) { "$label: not repeated" }

      // The drop is noticed only by the engine first: a note sent while Live Talk still looks connected is
      // refused with LIVE_CONNECTING; that refusal rolls the note back, so it is sent again once connected.
      f.states["t-1"] = status("t-1", "Booking a table")
      android.os.SystemClock.now += 20_000
      f.talk.step(observe)
      val refused = notes().last()
      check(refused.params.getString("text").contains("Booking a table"))
      refuse(refused)
      phase("reconnecting"); phase("connected")
      android.os.SystemClock.now += 20_000
      f.talk.step(observe)
      check(notes().count { it.params.getString("text").contains("Booking a table") } == 2) { "$label: refused note resent" }

      // R2-M1: the engine accepted a note (ok:true) but the connection died before its worker sent it.
      // After the engine's own reconnect the same, unchanged progress is shared again, once.
      f.states["t-1"] = status("t-1", "Confirming the reservation")
      android.os.SystemClock.now += 20_000
      f.talk.step(observe)
      val accepted = notes().last()
      check(accepted.params.getString("text").contains("Confirming the reservation"))
      AudioClient.latest.listener.event(JSONObject().put("type", "response").put("id", accepted.id).put("ok", true).put("result", JSONObject()).toString())
      phase("reconnecting"); phase("handshaking")
      f.talk.step(observe)
      check(notes().count { it.params.getString("text").contains("Confirming the reservation") } == 1) { "$label: nothing sent while reconnecting" }
      event(JSONObject().put("kind", "Mic").put("muted", false)); phase("connected")
      for (poll in 1..3) { f.talk.step(observe); android.os.SystemClock.now += 20_000 }
      check(notes().count { it.params.getString("text").contains("Confirming the reservation") } == 2) { "$label: accepted-then-lost note resent exactly once" }
      // Control: a plain quality update (no reconnect) never resends.
      phase("connected"); f.talk.step(observe)
      check(notes().count { it.params.getString("text").contains("Confirming the reservation") } == 2) { "$label: no resend without a reconnect" }
      println("PASS R2-M1 ($label): a note accepted before the connection dropped is shared again once after the engine reconnects")
      println("PASS R1-M3 ($label): progress changed during an engine reconnect, or refused with LIVE_CONNECTING, reaches the model once connected")
    } finally { f.close() }
  }
}
