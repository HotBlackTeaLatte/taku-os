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
private class InterleaveFixture {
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

/**
 * Host regression for CON-373 review R6: commands superseded or revoked while they wait (a second
 * steer, mute/resume) never disown a tracked task, and unreported results are never dropped silently.
 */
fun main() = runBlocking {
  // R6-M1a: two successive steers of background A; the untouched primary task B still reports.
  val superseded = InterleaveFixture()
  try {
    superseded.submit("a"); superseded.talk.step("observe")
    superseded.submit("b"); superseded.talk.step("observe")
    val firstSteer = CompletableDeferred<Unit>()
    superseded.delivery.onSteer = { _, _, text ->
      if (text == "Use station area") firstSteer.await()
      JSONObject().put("state", "accepted")
    }
    input("c", "Make the first task use the station area")
    tool("steer-c", "c", "steer", "Use station area", JSONObject().put("taskId", "t-1"))
    input("d", "Actually make the first task use the park area")
    tool("steer-d", "d", "steer", "Use park area", JSONObject().put("taskId", "t-1"))
    firstSteer.complete(Unit)
    superseded.talk.processCurrent()
    check(superseded.delivery.steered.size == 2)
    superseded.states["t-2"] = status("t-2", "completed")
    superseded.talk.step("observe")
    check(superseded.talk.snapshot!!.task!!.state == "completed") { "B UI stale: ${superseded.talk.snapshot!!.task}" }
    check(results().single().params.getString("text") == "Found three coffee shops") { "offers ${results().size}" }
    println("PASS R6-M1a: superseded steer of background A leaves primary B reported (UI completed, one offer)")
  } finally { superseded.close() }

  // R6-M1b: mute/resume while a steer awaits its receipt; the task keeps reporting after reconnect.
  val muted = InterleaveFixture()
  try {
    muted.submit("a"); muted.talk.step("observe")
    val reply = CompletableDeferred<Unit>()
    muted.delivery.onSteer = { _, _, _ -> reply.await(); JSONObject().put("state", "accepted") }
    input("b", "Use station area")
    tool("steer-b", "b", "steer", "Use station area")
    muted.talk.setMuted(true)
    muted.talk.setMuted(false)
    event(JSONObject().put("kind", "Mic").put("muted", false))
    reply.complete(Unit)
    muted.states["t-1"] = status("t-1", "completed")
    muted.talk.step("observe")
    check(muted.talk.snapshot!!.task!!.state == "completed") { "UI stale after mute: ${muted.talk.snapshot!!.task}" }
    check(results().size == 1) { "offers ${results().size}" }
    println("PASS R6-M1b: mute/resume during a pending steer keeps the task reported")
  } finally { muted.close() }

  // Control: lock while a command waits; later completion still reported.
  val lockedDuringWait = InterleaveFixture()
  try {
    lockedDuringWait.submit("a"); lockedDuringWait.talk.step("observe")
    val reply = CompletableDeferred<Unit>()
    lockedDuringWait.delivery.onSteer = { _, _, _ -> reply.await(); throw GatewayException("INPUT_REVOKED", "lock denied delivery") }
    input("b", "Use station area")
    tool("steer-b", "b", "steer", "Use station area")
    org.agentos.agent.home.ScreenState.isUsable = false
    reply.complete(Unit)
    org.agentos.agent.home.ScreenState.isUsable = true
    lockedDuringWait.states["t-1"] = status("t-1", "completed")
    lockedDuringWait.talk.step("observe")
    check(results().size == 1 && lockedDuringWait.talk.snapshot!!.task!!.state == "completed")
    println("PASS: lock during a pending command still reports the later completion")
  } finally { org.agentos.agent.home.ScreenState.isUsable = true; lockedDuringWait.close() }

  // R6-m1: results held during speech are never dropped; past the bound a new submit is refused explicitly.
  val held = InterleaveFixture()
  try {
    for (n in 1..10) {
      held.submit("held-$n")
      event(JSONObject().put("kind", "Speech").put("active", true))
      held.states["t-$n"]?.let { held.states["t-$n"] = status("t-$n", "completed") }
      held.talk.step("observe")
      event(JSONObject().put("kind", "Speech").put("active", false))
    }
    check(results().isEmpty())
    check(held.delivery.submitted.size == LiveTalk.MAX_TASKS) { "submitted ${held.delivery.submitted.size}" }
    val refusal = AudioClient.latest.calls.last { it.method == "audio.live.tool" }.params.getString("result")
    check(refusal.contains("RESULTS_PENDING")) { refusal }
    val tracked = held.talk.snapshot!!.tasks.mapNotNull { it.taskId }
    check((1..LiveTalk.MAX_TASKS).all { "t-$it" in tracked }) { "dropped an unreported result: $tracked" }
    // The model finishes its reply to the refused request; held results can now be reported.
    event(JSONObject().put("kind", "ResponseDone").put("responseId", "r-held").put("itemId", "held-10"))
    held.talk.step("observe"); held.talk.step("observeBackground")
    check(results().size == 1) { "a held result should now be offered" }
    println("PASS R6-m1: ${LiveTalk.MAX_TASKS} unreported results all kept; the next submit is refused with RESULTS_PENDING; reporting resumes")
  } finally { held.close() }

  // Control: a late acknowledgement of Q1 does not mark Q2 as announced.
  val lateAck = InterleaveFixture()
  try {
    lateAck.submit("a"); lateAck.talk.step("observe")
    lateAck.states["t-1"] = status("t-1", "needs_user", "Choose an area", "q-1")
    lateAck.talk.step("observe")
    val q1 = results().single()
    lateAck.states["t-1"] = status("t-1", "needs_user", "Choose a price range", "q-2")
    lateAck.talk.step("observe")
    check(results().size == 1)
    event(JSONObject().put("kind", "TaskResult").put("offerId", q1.params.getString("offerId")).put("sent", true))
    lateAck.talk.step("observe")
    check(results().size == 2 && results().last().params.getString("text").contains("price range"))
    println("PASS: late Q1 acknowledgement does not mark the newer Q2 announced")
  } finally { lateAck.close() }
  println("PASS LiveTalkInterleavingTest: superseded and revoked commands keep tasks reported; unreported results bounded without loss")
}
