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
private class ReplacementFixture(profile: String = "moss-live") {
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

private fun ReplacementFixture.busyContract(): MutableSet<String> {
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

/**
 * Host regression for CON-373 review R8: a correction or queued steer of a task in another conversation
 * replaces it in that conversation, waits through a two-phase cancellation, and is reported.
 */
fun main() = runBlocking {
  for (terminal in listOf("completed", "failed", "cancelled")) for (heard in listOf(false, true)) {
    val f = ReplacementFixture()
    try {
      val busy = f.busyContract()
      f.submit("a"); f.talk.step("observe")
      f.submit("b"); f.talk.step("observe")
      val aThread = f.delivery.submitted[0].threadId
      val bThread = f.delivery.submitted[1].threadId
      f.states["t-2"] = status("t-2", terminal).put("terminal", true)
      busy.remove(bThread)
      f.talk.step("observe")
      if (heard) ack()
      f.submit("c")
      check(f.delivery.submitted.size == 3)
      check(f.delivery.submitted.last().threadId != aThread)
      check(f.talk.snapshot!!.task!!.state == "accepted")
      check(f.states["t-1"]!!.getString("state") == "running")
      if (!heard) ack()
      f.states["t-3"] = status("t-3", "completed").put("reply", "C finished")
      f.talk.step("observe")
      check(results().last().params.getString("text") == "C finished")
      println("PASS R7-M1: B=$terminal, acknowledged=$heard; C accepted outside busy A and completion reported")
    } finally { f.close() }
  }

  val freeOrigin = ReplacementFixture()
  try {
    val busy = freeOrigin.busyContract()
    freeOrigin.submit("a"); freeOrigin.talk.step("observe")
    freeOrigin.submit("b"); freeOrigin.talk.step("observe")
    val origin = freeOrigin.delivery.submitted[0].threadId
    freeOrigin.states["t-1"] = status("t-1", "completed")
    busy.remove(origin)
    freeOrigin.talk.step("observeBackground"); ack()
    freeOrigin.submit("c")
    check(freeOrigin.delivery.submitted.last().threadId == origin)
    check(freeOrigin.talk.snapshot!!.task!!.state == "accepted")
    check(freeOrigin.states["t-2"]!!.getString("state") == "running")
    println("PASS: a free origin thread is reused while a separate background task remains running")
  } finally { freeOrigin.close() }

  // Real live/task-replace first acknowledges cancellation, then a later read sees terminal.
  for (action in listOf("correct", "steer")) {
    val f = ReplacementFixture(if (action == "correct") "fal-grok" else "moss-live")
    try {
      val busy = f.busyContract()
      f.submit("a"); f.talk.step("observe")
      f.submit("b")
      val aThread = f.delivery.submitted[0].threadId
      val bThread = f.delivery.submitted[1].threadId
      f.states["t-2"] = status("t-2", "queued").apply { remove("turnId") }
      f.talk.step("observe")
      var replacements = 0
      f.delivery.onTask = { method, request, id ->
        check(request.threadId == if (id == "t-1") aThread else bThread)
        if (method == "live/task-replace") {
          check(id == "t-2")
          replacements++
          JSONObject(f.states.getValue(id).toString()).put("cancellationRequested", true)
        } else f.states.getValue(id)
      }
      input("change", "Use park area instead")
      tool("change-b", "change", action, "Use park area instead",
        if (action == "correct") JSONObject() else JSONObject().put("taskId", "t-2"))
      check(replacements == 1 && f.delivery.submitted.size == 2)
      check(f.talk.session().field("command") != null)
      // Broker finishes cancellation; B's own thread is now available for its replacement.
      f.states["t-2"] = status("t-2", "cancelled").put("terminal", true).apply { remove("turnId") }
      busy.remove(bThread)
      f.talk.processCurrent()
      check(f.states["t-1"]!!.getString("state") == "running")
      // Both correct and a queued steer: exactly one replacement, in B's own conversation, accepted and reported.
      check(f.delivery.submitted.size == 3) { "$action submitted ${f.delivery.submitted.size}" }
      val replacement = f.delivery.submitted.last()
      check(replacement.threadId == bThread) { "$action replacement went to ${replacement.threadId}, not B's $bThread" }
      check(replacement.text.contains("Use park area instead"))
      check(f.delivery.steered.isEmpty())
      check(f.talk.snapshot!!.task!!.state == "accepted") { "$action replacement: ${f.talk.snapshot!!.task}" }
      check(f.talk.snapshot!!.tasks.none { it.taskId == "t-2" }) { "cancelled B should leave tracking" }
      val newId = f.talk.snapshot!!.task!!.taskId!!
      f.states[newId] = status(newId, "completed").put("reply", "Park area result")
      f.talk.step("observe")
      check(results().last().params.getString("text") == "Park area result")
      check(results().none { it.params.getString("text").contains("cancelled") }) { "replaced B announced as cancelled" }
      check(f.states["t-1"]!!.getString("state") == "running")
      println("PASS R8-M${if (action == "correct") 1 else 2}: $action of queued B in $bThread cancels B, sends one replacement there, reports it; A untouched")
    } finally { f.close() }
  }
  println("PASS LiveTalkReplacementTest: replacements stay in the replaced task's conversation and survive two-phase cancellation")
}
