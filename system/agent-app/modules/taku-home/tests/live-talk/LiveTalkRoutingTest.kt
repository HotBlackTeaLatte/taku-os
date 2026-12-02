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
private class RoutingFixture {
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
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", "moss-live")).toString())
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

/**
 * Host regression for CON-373 review R7: capacity refusal recovers after reporting, corrections replace
 * cleanly, and an independent request never lands in a conversation where an older task still runs.
 */
fun main() = runBlocking {
  val held = RoutingFixture()
  try {
    for (n in 1..8) {
      held.submit("held-$n")
      event(JSONObject().put("kind", "Speech").put("active", true))
      held.states["t-$n"] = status("t-$n", "completed").put("reply", "Result $n")
      held.talk.step("observe")
      event(JSONObject().put("kind", "Speech").put("active", false))
    }
    held.submit("refused")
    check(held.delivery.submitted.size == 8 && results().isEmpty())
    check(AudioClient.latest.calls.last { it.method == "audio.live.tool" }.params.getString("result").contains("RESULTS_PENDING"))
    event(JSONObject().put("kind", "ResponseDone").put("responseId", "done-refused").put("itemId", "refused"))
    for (n in 1..8) {
      held.talk.step("observe"); held.talk.step("observeBackground")
      check(results().size == n) { "offer $n missing: ${results().size}" }
      ack()
    }
    held.talk.step("observe"); held.talk.step("observeBackground")
    check(results().map { it.params.getString("text") }.toSet() == (1..8).map { "Result $it" }.toSet())
    held.submit("after-drain")
    check(held.delivery.submitted.size == 9)
    println("PASS: capacity refusal preserves all 8 distinct results; each offers once; after ACK drain a new submit succeeds")
  } finally { held.close() }

  for (replaceBackground in listOf(false, true)) {
    val correction = RoutingFixture()
    try {
      correction.submit("a"); correction.talk.step("observe")
      if (replaceBackground) { correction.submit("b"); correction.talk.step("observe") }
      correction.delivery.onTask = { method, _, id ->
        if (method == "live/task-replace") {
          correction.states[id] = status(id, "cancelled").put("terminal", true)
        }
        correction.states.getValue(id)
      }
      input("correct", "Use park area instead")
      tool("correct-a", "correct", "correct", "Use park area instead", JSONObject().put("taskId", "t-1"))
      correction.talk.step("observe"); correction.talk.step("observeBackground")
      val replacement = if (replaceBackground) "t-3" else "t-2"
      check(correction.delivery.submitted.last().text.contains("Use park area instead"))
      check(correction.talk.snapshot!!.tasks.none { it.taskId == "t-1" })
      check(results().isEmpty()) { "replaced task leaked an outcome" }
      correction.states[replacement] = status(replacement, "completed").put("reply", "Corrected result")
      correction.talk.step("observe"); ack()
      check(results().single().params.getString("text") == "Corrected result")
      if (replaceBackground) {
        correction.states["t-2"] = status("t-2", "completed").put("reply", "Unchanged B result")
        correction.talk.step("observeBackground")
        check(results().size == 2 && results().last().params.getString("text") == "Unchanged B result")
      }
      println("PASS: correction of ${if(replaceBackground) "background" else "primary"} A removes old task, reports replacement, preserves untouched task")
    } finally { correction.close() }
  }

  // PanelNativeServices.checkSubmit rejects a thread with an active turn. Distinct createThread
  // results matter: the repository fake always returns the same thread and cannot catch misrouting.
  val parallel = RoutingFixture()
  try {
    val busyThreads = mutableSetOf<String>()
    parallel.delivery.onSubmit = { request ->
      if (request.threadId in busyThreads) LiveReceipt("notSent", code = "THREAD_BUSY")
      else {
        busyThreads.add(request.threadId)
        val id = "t-${parallel.delivery.submitted.size}"
        parallel.states[id] = status(id)
        LiveReceipt("accepted", id)
      }
    }
    parallel.submit("a"); parallel.talk.step("observe")
    parallel.submit("b"); parallel.talk.step("observe")
    val aThread = parallel.delivery.submitted[0].threadId
    val bThread = parallel.delivery.submitted[1].threadId
    check(aThread != bThread)
    parallel.states["t-2"] = status("t-2", "completed").put("reply", "B finished")
    busyThreads.remove(bThread)
    parallel.talk.step("observe"); ack()
    parallel.submit("c")
    val attempted = parallel.delivery.submitted.last()
    check(attempted.threadId != aThread) { "C was routed into A's busy conversation $aThread" }
    check(parallel.talk.snapshot!!.task!!.state == "accepted") { "C not accepted: ${parallel.talk.snapshot!!.task}" }
    check(parallel.states["t-1"]!!.getString("state") == "running")
    val cId = parallel.talk.snapshot!!.task!!.taskId!!
    parallel.states[cId] = status(cId, "completed").put("reply", "C finished")
    parallel.talk.step("observe")
    check(results().last().params.getString("text") == "C finished") { "C completion not reported" }
    ack()
    check(parallel.talk.snapshot!!.tasks.any { it.taskId == "t-1" && it.state == "running" }) { "A disturbed" }
    // With A finished and reported, a later independent request may use the session's conversation again.
    parallel.states["t-1"] = status("t-1", "completed").put("reply", "A finished")
    busyThreads.remove(aThread)
    parallel.talk.step("observeBackground"); ack()
    parallel.submit("d")
    check(parallel.delivery.submitted.last().threadId == aThread) { "D should reuse the free conversation" }
    println("PASS R7-M1: A running in $aThread, B done in $bThread; C opens its own conversation, is accepted and reported; A undisturbed")
  } finally { parallel.close() }
  println("PASS LiveTalkRoutingTest: capacity recovery, corrections, independent requests beside running tasks")
}
