// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant
import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.*
import org.agentos.audio.AudioClient
import org.json.JSONObject

private fun engineEvent(client: AudioClient, data: JSONObject) =
  client.listener.event(JSONObject().put("type", "event").put("data", data.put("sessionId", "engine")).toString())
private fun liveEvent(client: AudioClient, value: JSONObject) = engineEvent(client, JSONObject().put("kind", "Live").put("live", value))
private fun openOk(client: AudioClient, timing: JSONObject) {
  val open = client.calls.last { it.method == "audio.session.open" }
  client.listener.event(JSONObject().put("type", "response").put("id", open.id).put("ok", true).put("result",
    JSONObject().put("sessionId", "engine").put("profileId", "moss-live").put("connectTiming", timing)).toString())
}
private fun engineTimings(ok: Boolean, extra: JSONObject.() -> Unit = {}) = JSONObject().put("ok", ok).put("dnsMs", 21).put("tlsMs", 80)
  .put("attachRttMs", 90).put("audioParallel", true).put("audioWaitMs", 0).put("totalEngineMs", 400).put("videoStartMs", JSONObject.NULL).apply(extra)

/** App-side connect breakdown, the one-shot prewarmed engine connection and the detached conversation binding. */
fun main() {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val delivery = LiveTalkDelivery()
  val talk = LiveTalk(Context(), scope, delivery, {}, {})
  try {
    // M4: a spare bound during admission is adopted once; promotion still happens on adoption.
    talk.begin(null, entry = "power_key")
    talk.prewarm()
    val spare = AudioClient.latest
    val created = AudioClient.created
    spare.listener.connected() // handshake completes while settings are read
    talk.noteConnectStage(talk.snapshot!!.sessionId, "settingsReadMs", 35)
    SystemClock.now += 50
    talk.connect(talk.snapshot!!.sessionId)
    check(AudioClient.created == created && AudioClient.latest === spare) { "no second binding when a spare exists" }
    check(spare.promotions == 1 && spare.connects == 1) { "adoption still promotes the engine to the foreground" }
    check(spare.calls.count { it.method == "audio.session.open" } == 1) { "a configured spare opens at once" }
    // Honest readiness: progress before the engine is ready never shows an active session.
    liveEvent(spare, JSONObject().put("kind", "Connection").put("phase", "handshaking"))
    check(talk.snapshot!!.lifecycle == "connecting")
    openOk(spare, JSONObject().put("configCacheHit", true).put("configRefreshMs", JSONObject.NULL))
    SystemClock.now += 400
    liveEvent(spare, JSONObject().put("kind", "Mic").put("muted", false))
    liveEvent(spare, JSONObject().put("kind", "Connection").put("phase", "connected").put("timings", engineTimings(true)))
    val ok = talk.snapshot!!.connection.timings!!
    check(talk.snapshot!!.lifecycle == "active")
    check(ok.getString("entry") == "power_key" && ok.getBoolean("ok") && ok.getLong("settingsReadMs") == 35L && ok.getLong("preConnectMs") == 50L)
    check(ok.optLong("bindAndCapsMs", -1) == 0L && ok.optBoolean("spareClient") && ok.getBoolean("configCacheHit") && ok.isNull("configRefreshMs")) { "app stages: $ok" }
    check(ok.getLong("dnsMs") == 21L && ok.getLong("totalConnectMs") == 450L && ok.isNull("videoStartMs")) { "merged: $ok" }
    check(talk.snapshot!!.json().getJSONObject("connection").getJSONObject("timings").getString("entry") == "power_key")
    check(android.util.Log.lines.any { it.startsWith("LiveTalk connectTiming ") && it.contains("entry=power_key") && it.contains("ok=true") })
    // The first shared keyframe completes the same breakdown without starting a new attempt.
    liveEvent(spare, JSONObject().put("kind", "Connection").put("phase", "connected")
      .put("timings", engineTimings(true) { put("update", "video"); put("videoStartMs", 310) }))
    check(talk.snapshot!!.connection.timings!!.getLong("videoStartMs") == 310L && talk.snapshot!!.connection.timings!!.getLong("totalConnectMs") == 450L)
    talk.close()
    check(talk.snapshot!!.connection.timings!!.getString("entry") == "power_key") { "kept after close for diagnosis" }
    println("PASS M4: prewarmed engine connection adopted once, promotion kept, closed sessions never reuse it")

    // A new conversation never reuses the previous connection; an unadopted spare closes with the session.
    talk.begin(null, entry = "chat")
    talk.connect(talk.snapshot!!.sessionId)
    check(AudioClient.latest !== spare && AudioClient.latest.connects == 1)
    val chatClient = AudioClient.latest
    talk.close()
    talk.begin(null, entry = "power_key"); talk.prewarm()
    val unused = AudioClient.latest
    talk.close()
    check(unused.closed && unused !== chatClient)

    // B1 seen from the app: a failed connect keeps the engine stages and the failure.
    talk.begin(null, entry = "chat")
    talk.connect(talk.snapshot!!.sessionId)
    val failing = AudioClient.latest
    failing.listener.connected()
    openOk(failing, JSONObject().put("configCacheHit", false).put("configRefreshMs", 18))
    liveEvent(failing, JSONObject().put("kind", "Connection").put("phase", "failed")
      .put("timings", engineTimings(false) { put("failure", "NETWORK_FAILED"); put("tlsMs", JSONObject.NULL) }))
    engineEvent(failing, JSONObject().put("kind", "Closed").put("reason", "NETWORK_FAILED"))
    val failed = talk.snapshot!!.connection.timings!!
    check(!failed.getBoolean("ok") && failed.getString("failure") == "NETWORK_FAILED" && failed.getLong("dnsMs") == 21L && failed.isNull("tlsMs"))
    check(failed.getLong("configRefreshMs") == 18L && !failed.getBoolean("configCacheHit") && failed.getString("entry") == "chat")
    check(talk.snapshot!!.lifecycle in setOf("disconnected", "failed"))
    talk.close()
    println("PASS B1: failed connect keeps engine stages, refresh cost and failure code in LiveTalkSnapshot")

    // M2: a detached entry's conversation binds after the connection started; requests wait for it.
    val thread = CompletableDeferred<String>()
    talk.begin(null, entry = "power_key")
    val sessionId = talk.snapshot!!.sessionId
    talk.awaitThread(sessionId, thread)
    talk.connect(sessionId)
    val detached = AudioClient.latest
    detached.listener.connected()
    openOk(detached, JSONObject().put("configCacheHit", true))
    liveEvent(detached, JSONObject().put("kind", "Mic").put("muted", false))
    talk.bindHandoff("ignored") // generation > 0: the handoff binding is (correctly) ignored
    check(talk.snapshot!!.threadId == null)
    delivery.onSubmit = { LiveReceipt("accepted", "t-1") }
    liveEvent(detached, JSONObject().put("kind", "Input").put("itemId", "u1").put("text", "打开地图").put("final", true))
    liveEvent(detached, JSONObject().put("kind", "Tool").put("callId", "c1").put("itemId", "u1").put("action", "submit").put("text", "打开地图").put("args", "{}"))
    check(delivery.submitted.isEmpty()) { "the request waits for the conversation being created" }
    thread.complete("thread-parallel")
    talk.bindThread(sessionId, "thread-parallel")
    runBlocking { delay(50) }
    check(talk.snapshot!!.threadId == "thread-parallel")
    check(delivery.submitted.single().threadId == "thread-parallel") { "no duplicate conversation: ${delivery.submitted}" }
    talk.bindThread(sessionId, "late-other")
    check(talk.snapshot!!.threadId == "thread-parallel") { "a bound conversation is never replaced" }
    talk.close()
    println("PASS M2: bindThread after connect, early request awaits the shared conversation, no duplicate thread")

    // Wake word: the engine already runs the session; Live Talk attaches to it instead of opening one.
    talk.begin(null, entry = "always_on_wake")
    talk.connect(talk.snapshot!!.sessionId, attachTo = "audio-7")
    val woken = AudioClient.latest
    check(woken.promotions == 0) { "an attached wake session keeps the engine's own foreground service" }
    check(talk.attachedTo("audio-7") && !talk.attachedTo("audio-8")) { "attach target is known for idempotent repeats" }
    woken.listener.connected()
    check(woken.calls.none { it.method == "audio.session.open" }) { "no second session is opened" }
    val attach = woken.calls.single { it.method == "audio.session.attach" }
    check(attach.params.getString("sessionId") == "audio-7" && attach.params.length() == 1) { "attach names only the engine session: ${attach.params}" }
    woken.listener.event(JSONObject().put("type", "response").put("id", attach.id).put("ok", true).put("result",
      JSONObject().put("sessionId", "engine").put("profileId", "moss-live")).toString())
    check(talk.snapshot!!.provider == "moss-live" && talk.snapshot!!.video.source == "none")
    // Replayed events from before the attach drive the same state as live ones.
    liveEvent(woken, JSONObject().put("kind", "Mic").put("muted", false))
    liveEvent(woken, JSONObject().put("kind", "Connection").put("phase", "connected").put("timings", engineTimings(true)))
    check(talk.snapshot!!.lifecycle == "active") { "attached wake session is active: ${talk.snapshot!!.lifecycle}" }
    check(talk.attachedTo("audio-7")) { "a repeated notice for the live attachment is a no-op" }
    // The audio process dies: the connection ends, and a new process may reuse the same session id.
    engineEvent(woken, JSONObject().put("kind", "Closed").put("reason", "ENGINE_UNAVAILABLE"))
    check(talk.snapshot!!.lifecycle in setOf("failed", "disconnected"))
    check(!talk.attachedTo("audio-7")) { "an ended connection no longer counts as attached to its old id" }
    talk.close()
    check(!talk.attachedTo("audio-7"))
    talk.begin(null, entry = "always_on_wake")
    talk.connect(talk.snapshot!!.sessionId, attachTo = "audio-7")
    val reborn = AudioClient.latest
    check(reborn !== woken) { "the new engine session gets its own connection" }
    reborn.listener.connected()
    check(reborn.calls.single { it.method == "audio.session.attach" }.params.getString("sessionId") == "audio-7") { "attach is sent again" }
    talk.close()
    // A wake session that ended before Live Talk reached it fails the attach like a refused open.
    talk.begin(null, entry = "always_on_wake")
    talk.connect(talk.snapshot!!.sessionId, attachTo = "audio-9")
    val late = AudioClient.latest
    late.listener.connected()
    val lateAttach = late.calls.single { it.method == "audio.session.attach" }
    late.listener.event(JSONObject().put("type", "response").put("id", lateAttach.id).put("ok", false)
      .put("error", JSONObject().put("code", "SESSION_NOT_FOUND")).toString())
    check(talk.snapshot!!.lifecycle in setOf("failed", "disconnected") && talk.snapshot!!.error == "SESSION_NOT_FOUND") { "late attach: ${talk.snapshot}" }
    talk.close()
    println("PASS wake attach: Live Talk attaches to the engine's wake session without opening or promoting")
  } finally { talk.close(); scope.cancel() }
}
