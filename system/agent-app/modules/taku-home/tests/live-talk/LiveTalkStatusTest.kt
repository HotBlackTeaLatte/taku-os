// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.audio.AudioClient
import org.json.JSONObject
import kotlin.coroutines.*
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

private fun Any.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
private fun LiveTalk.session() = field("session")!!
private suspend fun LiveTalk.step(name: String) = suspendCoroutine<Any?> { continuation ->
  try {
    val method = javaClass.declaredMethods.single { it.name == name && it.parameterCount == 2 }
    val result = method.apply { isAccessible = true }.invoke(this, session(), continuation)
    if (result !== COROUTINE_SUSPENDED) continuation.resume(result)
  } catch (failure: java.lang.reflect.InvocationTargetException) { continuation.resumeWithException(failure.targetException) }
}
private fun event(value: JSONObject) {
  AudioClient.latest.listener.event(JSONObject().put("type", "event").put("data", JSONObject()
    .put("sessionId", "engine").put("kind", "Live").put("live", value)).toString())
}
private fun input(id: String, text: String) = event(JSONObject().put("kind", "Input").put("itemId", id).put("text", text).put("final", true))
private fun tool(id: String, item: String, action: String, text: String, args: JSONObject = JSONObject()) =
  event(JSONObject().put("kind", "Tool").put("callId", id).put("itemId", item).put("action", action).put("text", text).put("args", args.toString()))
private fun status(id: String, state: String = "running", progress: String = "Searching coffee shops", pendingKey: String? = null) =
  JSONObject().put("taskId", id).put("turnId", "turn-$id").put("state", state).apply { pendingKey?.let { put("pendingKey", it) } }
    .put("terminal", state == "completed").put("needsUser", state == "needs_user").put("progress", progress)
    .put("reply", if (state == "completed") "Found three coffee shops" else "")
private fun results() = AudioClient.latest.calls.filter { it.method == "audio.live.result" }
private class StatusFixture(profile: String = "moss-live") {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val delivery = LiveTalkDelivery()
  val states = mutableMapOf<String, JSONObject>()
  val talk = LiveTalk(Context(), scope, delivery, {}, {})
  init {
    android.media.AudioManager.currentMode = android.media.AudioManager.RINGER_MODE_VIBRATE
    org.agentos.agent.home.ScreenState.isUsable = true
    delivery.onSubmit = { val id = "t-${delivery.submitted.size}"; states[id] = status(id); LiveReceipt("accepted", id) }
    delivery.onTask = { _, _, id -> states.getValue(id) }
    talk.begin(null); talk.connect(talk.snapshot!!.sessionId)
    val client = AudioClient.latest
    client.listener.connected()
    val call = client.calls.last { it.method == "audio.session.open" }
    client.listener.event(JSONObject().put("type", "response").put("id", call.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", profile)).toString())
    event(JSONObject().put("kind", "Mic").put("muted", false))
  }
  fun submit(item: String) {
    input(item, "Find coffee shops")
    tool("submit-$item", item, "submit", "Find three nearby quiet coffee shops")
  }
  fun close() { talk.close(); scope.cancel() }
}


private suspend fun LiveTalk.processCurrent() = suspendCoroutine<Any?> { continuation ->
  val method = javaClass.declaredMethods.single { it.name == "process" && it.parameterCount == 3 }
  val s = session()
  try {
    val result = method.apply { isAccessible = true }.invoke(this, s, s.field("command")!!, continuation)
    if (result !== COROUTINE_SUSPENDED) continuation.resume(result)
  } catch (failure: java.lang.reflect.InvocationTargetException) { continuation.resumeWithException(failure.targetException) }
}

private fun ack() = event(JSONObject().put("kind", "TaskResult")
  .put("offerId", results().last().params.getString("offerId")).put("sent", true))

private fun StatusFixture.busyContract(): MutableSet<String> {
  val busy = mutableSetOf<String>()
  delivery.onSubmit = { request ->
    if (request.threadId in busy) LiveReceipt("notSent", code = "THREAD_BUSY")
    else {
      busy.add(request.threadId)
      val id = "t-${delivery.submitted.size}"
      states[id] = status(id)
      LiveReceipt("accepted", id)
    }
  }
  return busy
}

private fun statusReply(call: String) = AudioClient.latest.calls.lastOrNull {
  it.method == "audio.live.tool" && it.params.optString("callId") == call
}
private fun terminalResult(text: String = "Found three quiet coffee shops") =
  status("t-1", "completed").put("reply", text)

/**
 * Host regression for CON-373 review R9: live `status` replies follow the connection that asked,
 * deduplicate announcements only once accepted, and return a single task's whole stored result.
 */
fun main() = runBlocking {
  // Control: the normal, connected status query carries a newly completed result.
  val fresh = StatusFixture()
  try {
    fresh.submit("a"); fresh.talk.step("observe")
    fresh.states["t-1"] = terminalResult()
    tool("fresh-status", "a", "status", "")
    val freshReply = statusReply("fresh-status")!!
    check(freshReply.params.getString("result").contains("three quiet coffee shops"))
    fresh.talk.step("observe")
    check(results().isEmpty()) { "announced while the status reply was unconfirmed" }
    AudioClient.latest.listener.event(JSONObject().put("type", "response").put("id", freshReply.id).put("ok", true).put("result", JSONObject()).toString())
    fresh.talk.step("observe")
    check(results().isEmpty()) { "announced while waiting for the provider's confirmation" }
    event(JSONObject().put("kind", "ToolDelivered").put("callId", "fresh-status"))
    fresh.talk.step("observe")
    check(results().isEmpty()) { "announced again after the provider confirmed the status reply" }
    println("PASS: current-connection status returns the fresh result; once the provider confirms it, it is not announced again")
  } finally { fresh.close() }

  // Suspends only the explicit query. Periodic observation remains an independent read.
  val resumed = StatusFixture()
  try {
    resumed.submit("a"); resumed.talk.step("observe")
    val pending = CompletableDeferred<JSONObject>()
    var nextRead = true
    resumed.delivery.onTask = { _, _, id ->
      if (nextRead) { nextRead = false; pending.await() } else resumed.states.getValue(id)
    }
    val beforeGeneration = resumed.talk.snapshot!!.generation
    tool("old-status", "a", "status", "")
    check(statusReply("old-status") == null)
    resumed.talk.setMuted(true)
    event(JSONObject().put("kind", "Mic").put("muted", true))
    resumed.talk.setMuted(false)
    event(JSONObject().put("kind", "Mic").put("muted", false))
    check(resumed.talk.snapshot!!.generation > beforeGeneration)
    resumed.states["t-1"] = terminalResult("Result that nobody heard")
    pending.complete(resumed.states.getValue("t-1"))
    check(statusReply("old-status") == null) { "a status reply was sent for a call the reconnect ended" }
    repeat(2) { resumed.talk.step("observe"); resumed.talk.step("observeBackground") }
    check(resumed.talk.snapshot!!.task!!.state == "completed")
    check(results().single().params.getString("text") == "Result that nobody heard") { "completion not announced: ${results().size}" }
    println("PASS R9-M1: a status query across mute/resume sends nothing for the ended call; the completion is announced")
  } finally { resumed.close() }

  // Control: lock during the await does not send or consume the private result.
  val locked = StatusFixture()
  try {
    locked.submit("a"); locked.talk.step("observe")
    val pending = CompletableDeferred<JSONObject>()
    var nextRead = true
    locked.delivery.onTask = { _, _, id -> if(nextRead) { nextRead=false; pending.await() } else locked.states.getValue(id) }
    tool("locked-status", "a", "status", "")
    org.agentos.agent.home.ScreenState.isUsable = false
    locked.talk.refreshLock()
    locked.states["t-1"] = terminalResult("Private result after unlocking")
    pending.complete(locked.states.getValue("t-1"))
    check(!statusReply("locked-status")!!.params.getString("result").contains("Private result"))
    org.agentos.agent.home.ScreenState.isUsable = true
    locked.talk.refreshLock(); locked.talk.step("observe")
    check(results().last().params.getString("text") == "Private result after unlocking")
    println("PASS: a lock during status refresh returns only the generic status; unlock still offers the private result")
  } finally { org.agentos.agent.home.ScreenState.isUsable = true; locked.close() }

  // Control: close while refreshing must not publish a reply into a closed conversation.
  val closed = StatusFixture()
  try {
    closed.submit("a"); closed.talk.step("observe")
    val pending = CompletableDeferred<JSONObject>()
    closed.delivery.onTask = { _, _, _ -> pending.await() }
    tool("closed-status", "a", "status", "")
    closed.talk.close()
    pending.complete(terminalResult())
    check(statusReply("closed-status") == null && results().isEmpty())
    println("PASS: close during status refresh suppresses the old reply")
  } finally { closed.close() }

  val longResult = StatusFixture()
  try {
    longResult.submit("a"); longResult.talk.step("observe")
    val body = "Verified research detail. ".repeat(80) + " FINAL_CONCLUSION_42"
    check(body.length in 2001..2400)
    longResult.states["t-1"] = terminalResult(body)
    tool("long-status", "a", "status", "")
    val reply = statusReply("long-status")!!.params.getString("result")
    check(reply.contains("FINAL_CONCLUSION_42")) { "single-task status lost the end of the stored result" }
    println("PASS R9-M3: a ${body.length}-character result is returned whole by a single-task status")
  } finally { longResult.close() }

  // R9-M1: a status reply the engine refuses leaves its result to be announced.
  val refused = StatusFixture()
  try {
    refused.submit("a"); refused.talk.step("observe")
    refused.states["t-1"] = terminalResult("Refused reply result")
    tool("refused-status", "a", "status", "")
    val reply = statusReply("refused-status")!!
    AudioClient.latest.listener.event(JSONObject().put("type", "response").put("id", reply.id).put("ok", false)
      .put("error", JSONObject().put("code", "SESSION_CHANGED")).toString())
    refused.talk.step("observe")
    check(results().single().params.getString("text") == "Refused reply result") { "refused status swallowed the result" }
    println("PASS R9-M1: a refused status reply keeps its result unreported, and it is announced")
  } finally { refused.close() }
  // R10-M1: engine IPC "ok" only means queued. A mute/resume before the provider confirms releases the
  // held result, whether the ok came before the mute, after the resume, or the reply was refused.
  for (timing in listOf("ok-before-mute", "ok-after-resume", "refused-after-resume")) {
    val f = StatusFixture()
    try {
      f.submit("a"); f.talk.step("observe")
      f.states["t-1"] = terminalResult("Completion before provider delivery")
      tool("status-$timing", "a", "status", "")
      val reply = statusReply("status-$timing")!!
      fun ipc(ok: Boolean) = AudioClient.latest.listener.event(JSONObject().put("type", "response")
        .put("id", reply.id).put("ok", ok).put("result", JSONObject())
        .put("error", JSONObject().put("code", "SESSION_CHANGED")).toString())
      if (timing == "ok-before-mute") ipc(true)
      f.talk.setMuted(true)
      event(JSONObject().put("kind", "Mic").put("muted", true))
      f.talk.setMuted(false)
      event(JSONObject().put("kind", "Mic").put("muted", false))
      if (timing != "ok-before-mute") ipc(timing == "ok-after-resume")
      repeat(2) { f.talk.step("observe"); f.talk.step("observeBackground") }
      check(results().size == 1 && results().single().params.getString("text") == "Completion before provider delivery") {
        "$timing: completion offers ${results().size}" }
      println("PASS R10-M1: status reply with $timing, then mute/resume before provider confirmation: completion announced once")
    } finally { f.close() }
  }
  println("PASS LiveTalkStatusTest: status replies follow the connection, count as reported only when accepted, and carry whole results")
}
