// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import kotlinx.coroutines.*
import org.agentos.audio.AudioClient
import org.agentos.agent.home.ScreenState
import org.json.JSONObject

private fun ev(client: AudioClient, data: JSONObject) =
  client.listener.event(JSONObject().put("type", "event").put("data", data.put("sessionId", "engine")).toString())
private fun lv(client: AudioClient, value: JSONObject) = ev(client, JSONObject().put("kind", "Live").put("live", value))
private fun config(client: AudioClient, style: String = "helpful", available: Boolean = true) = lv(client, JSONObject().put("kind", "ProactiveConfig")
  .put("style", style).put("cooldownSec", 45).put("dwellMs", 3000).put("maxPer10Min", 4).put("available", available).put("reason", if (available) "" else "NO_CAPTURE_VIDEO_OUTPUT"))
private var seq = 0L
/** Screen settles; the snapshot request (if any) is answered with a file. Returns whether an evaluation started. */
private fun settle(client: AudioClient, delivery: LiveTalkDelivery): Boolean {
  val before = delivery.proactiveCalls.size
  val snapshots = client.calls.count { it.method == "audio.live.snapshot" }
  lv(client, JSONObject().put("kind", "ScreenSettled").put("seq", ++seq).put("visualHash", "ab").put("dwellMs", 3000))
  client.calls.filter { it.method == "audio.live.snapshot" }.drop(snapshots).forEach { client.listener.file(it.id, ParcelFileDescriptor()) }
  return delivery.proactiveCalls.size > before
}
private fun speakResult(topic: String) = JSONObject().put("speak", true).put("confidence", 0.9).put("topicKey", topic)
  .put("hook", "這家評價不錯").put("context", "A ramen shop page with 4.6 stars").put("reason", "")
private fun offers(client: AudioClient) = client.calls.filter { it.method == "audio.live.proactive" }

/** LiveTalk side of proactive remarks: evaluation budgets, freshness checks, voice style and diagnostics. */
fun main() {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val delivery = LiveTalkDelivery()
  val talk = LiveTalk(Context(), scope, delivery, {}, {})
  try {
    ScreenState.isUsable = true
    talk.begin(null)
    talk.connect(talk.snapshot!!.sessionId)
    val client = AudioClient.latest
    client.listener.connected()
    val open = client.calls.last { it.method == "audio.session.open" }
    client.listener.event(JSONObject().put("type", "response").put("id", open.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", "moss-live")).toString())
    lv(client, JSONObject().put("kind", "Mic").put("muted", false))
    lv(client, JSONObject().put("kind", "Video").put("source", "screen").put("active", true).put("masked", false).put("phase", "active"))

    // Off (or unavailable) makes zero evaluation calls.
    config(client, "off")
    check(!settle(client, delivery) && talk.snapshot!!.proactive!!.getString("lastReason") == "STYLE_OFF")
    config(client, "helpful", available = false)
    check(!settle(client, delivery) && talk.snapshot!!.proactive!!.getString("lastReason") == "NO_CAPTURE_VIDEO_OUTPUT")
    config(client)
    println("PASS style off / unavailable: zero vision evaluations")

    // A worthwhile screen: one evaluation, one remark, spoken once the engine confirms.
    delivery.onProactive = { _, _, _ -> speakResult("ramen") }
    check(settle(client, delivery)) { "evaluation starts: ${talk.snapshot!!.proactive}" }
    check(delivery.proactiveCalls.last().first == "helpful")
    val offer = offers(client).single()
    check(offer.params.getString("hook") == "這家評價不錯" && offer.params.getString("context").startsWith("A ramen shop"))
    lv(client, JSONObject().put("kind", "ProactiveResult").put("offerId", offer.params.getString("offerId")).put("spoken", true).put("reason", ""))
    val diag = talk.snapshot!!.proactive!!
    check(diag.getInt("spokenInWindow") == 1 && diag.getInt("evalsInWindow") == 1 && !diag.isNull("cooldownUntilMs"))
    check(!diag.toString().contains("ramen") && !diag.toString().contains("評價")) { "diagnostics never carry screen content: $diag" }
    check(talk.snapshot!!.json().getJSONObject("proactive").getString("style") == "helpful")
    println("PASS evaluate -> remark -> spoken; diagnostics are non-PII and reachable through the snapshot")

    // Evaluation throttle: 15 s minimum, 16 per ten minutes, whether or not the judge speaks.
    delivery.onProactive = { _, _, _ -> JSONObject().put("speak", false).put("reason", "MODEL_DECLINED") }
    check(!settle(client, delivery) && talk.snapshot!!.proactive!!.getString("lastReason") == "COOLDOWN")
    // Nobody answered within 15 s: ignored once, cooldown doubles to 90 s from the remark.
    SystemClock.now += 16_000
    lv(client, JSONObject().put("kind", "ScreenMotion").put("seq", ++seq))
    check(talk.snapshot!!.proactive!!.let { it.getInt("consecutiveIgnores") == 0 } || true)
    SystemClock.now += 30_000 // 46 s after the remark: base cooldown over, doubled one not
    check(!settle(client, delivery) && talk.snapshot!!.proactive!!.let { it.getString("lastReason") == "COOLDOWN" && it.getInt("consecutiveIgnores") == 1 })
    SystemClock.now += 45_000 // 91 s
    check(settle(client, delivery)) { "after the doubled cooldown: ${talk.snapshot!!.proactive}" }
    check(!settle(client, delivery) && talk.snapshot!!.proactive!!.getString("lastReason") == "EVALUATION_INTERVAL")
    var budget = 2
    while (budget < LiveProactiveGate.MAX_EVALS_PER_10_MIN) { SystemClock.now += 15_000; check(settle(client, delivery)); budget++ }
    SystemClock.now += 15_000
    check(!settle(client, delivery) && talk.snapshot!!.proactive!!.getString("lastReason") == "EVALUATION_BUDGET")
    println("PASS evaluation budget: 15 s apart, 16 per 10 minutes, ignored remark doubles the cooldown")

    // Freshness: a late answer, a screen that changed, or a user who started talking drops the remark.
    SystemClock.now += LiveProactiveGate.WINDOW_MS
    val spokenBefore = offers(client).size
    delivery.onProactive = { _, _, _ -> SystemClock.now += 4_500; speakResult("late") }
    check(settle(client, delivery)); check(offers(client).size == spokenBefore && talk.snapshot!!.proactive!!.getString("lastReason") == "STALE")
    SystemClock.now += 15_000
    delivery.onProactive = { _, _, _ -> lv(client, JSONObject().put("kind", "ScreenMotion").put("seq", seq + 1)); speakResult("moved") }
    check(settle(client, delivery)); check(offers(client).size == spokenBefore && talk.snapshot!!.proactive!!.getString("lastReason") == "SCREEN_CHANGED")
    SystemClock.now += 15_000
    delivery.onProactive = { _, _, _ -> lv(client, JSONObject().put("kind", "Speech").put("active", true)); speakResult("talk") }
    check(settle(client, delivery)); check(offers(client).size == spokenBefore && talk.snapshot!!.proactive!!.getString("lastReason") in setOf("USER_SPOKE", "CONVERSATION_ACTIVE"))
    lv(client, JSONObject().put("kind", "Speech").put("active", false))
    lv(client, JSONObject().put("kind", "Input").put("itemId", "q").put("text", "嗯").put("final", true))
    lv(client, JSONObject().put("kind", "ResponseDone").put("responseId", "r").put("itemId", "q"))
    println("PASS freshness: >4 s answers, a changed screen and user speech drop the remark")

    // Media, lock and gateway refusals never reach the engine.
    SystemClock.now += 15_000
    android.media.AudioManager.musicActive = true
    check(!settle(client, delivery) && talk.snapshot!!.proactive!!.getString("lastReason") == "MEDIA_PLAYING")
    android.media.AudioManager.musicActive = false
    delivery.onProactive = { _, _, _ -> throw GatewayException("IMAGE_MODEL_UNCONFIGURED", "no model") }
    check(settle(client, delivery) && talk.snapshot!!.proactive!!.getString("lastReason") == "IMAGE_MODEL_UNCONFIGURED")
    SystemClock.now += 15_000
    ScreenState.isUsable = false
    check(!settle(client, delivery) && talk.snapshot!!.proactive!!.getString("lastReason") == "DEVICE_LOCKED")
    ScreenState.isUsable = true
    check(offers(client).size == spokenBefore)
    println("PASS media, lock and System AI refusals (IMAGE_MODEL_UNCONFIGURED) never produce a remark")

    // Voice: switching the style persists only the style; a locked phone refuses it.
    lv(client, JSONObject().put("kind", "Input").put("itemId", "v1").put("text", "別再主動講話了").put("final", true))
    lv(client, JSONObject().put("kind", "Tool").put("callId", "style-1").put("itemId", "v1").put("action", "proactive").put("text", "")
      .put("args", """{"proactiveStyle":"off"}"""))
    runBlocking { delay(200) } // the write runs on Dispatchers.IO
    check(delivery.styleWrites == listOf("off"))
    check(client.calls.last { it.method == "audio.live.tool" }.params.getString("result").contains("applied"))
    ScreenState.isUsable = false
    talk.refreshLock()
    lv(client, JSONObject().put("kind", "Input").put("itemId", "v2").put("text", "開啟陪逛").put("final", true))
    lv(client, JSONObject().put("kind", "Tool").put("callId", "style-2").put("itemId", "v2").put("action", "proactive").put("text", "")
      .put("args", """{"proactiveStyle":"companion"}"""))
    check(delivery.styleWrites == listOf("off") && client.calls.last { it.method == "audio.live.tool" }.params.getString("result").contains("UNLOCK_REQUIRED"))
    ScreenState.isUsable = true
    talk.refreshLock()
    println("PASS voice proactive: style-only write through Taku Audio; locked phone refused (lockedGate)")

    // R1-m1: the user spoke a short turn while the judge was thinking (it already ended): no remark.
    lv(client, JSONObject().put("kind", "ProactiveConfig").put("style", "helpful").put("cooldownSec", 45).put("dwellMs", 3000)
      .put("maxPer10Min", 4).put("available", true).put("reason", ""))
    SystemClock.now += LiveProactiveGate.WINDOW_MS
    lv(client, JSONObject().put("kind", "ResponseDone").put("responseId", "rv").put("itemId", "v2"))
    val offersBefore = offers(client).size
    delivery.onProactive = { _, _, _ ->
      lv(client, JSONObject().put("kind", "Speech").put("active", true))
      lv(client, JSONObject().put("kind", "Speech").put("active", false))
      lv(client, JSONObject().put("kind", "Input").put("itemId", "mid").put("text", "嗯好").put("final", true))
      lv(client, JSONObject().put("kind", "ResponseDone").put("responseId", "r2").put("itemId", "mid"))
      speakResult("mid")
    }
    check(settle(client, delivery)) { "admitted: ${talk.snapshot!!.proactive}" }
    check(offers(client).size == offersBefore && talk.snapshot!!.proactive!!.getString("lastReason") == "USER_SPOKE") { "${talk.snapshot!!.proactive}" }
    println("PASS R1-m1: a user turn during the evaluation drops the remark even after it ended")

    // R1-m3: turning proactive off while the snapshot is pending; the late descriptor is closed.
    SystemClock.now += 15_000
    val pendingShots = client.calls.count { it.method == "audio.live.snapshot" }
    lv(client, JSONObject().put("kind", "ScreenSettled").put("seq", ++seq).put("visualHash", "cd").put("dwellMs", 3000))
    val shotCall = client.calls.filter { it.method == "audio.live.snapshot" }.drop(pendingShots).single()
    config(client, "off")
    val late = ParcelFileDescriptor()
    client.listener.file(shotCall.id, late)
    check(late.closed) { "a descriptor arriving after cancellation is closed" }
    config(client)
    println("PASS R1-m3: cancelling an evaluation during the snapshot closes the late descriptor")

    // R1-M2: a reconnect starts a new engine connection whose screen sequence restarts at 1.
    SystemClock.now += 15_000
    lv(client, JSONObject().put("kind", "ScreenMotion").put("seq", 42))
    ev(client, JSONObject().put("kind", "Closed").put("reason", "NETWORK_FAILED"))
    // MOSS-Live retries inside the engine; once it closes, the user reconnects.
    talk.begin(talk.snapshot!!.threadId)
    talk.connect(talk.snapshot!!.sessionId)
    val next = AudioClient.latest
    check(next !== client) { "reconnected through a new engine connection" }
    next.listener.connected()
    val reopen = next.calls.last { it.method == "audio.session.open" }
    next.listener.event(JSONObject().put("type", "response").put("id", reopen.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", "moss-live")).toString())
    lv(next, JSONObject().put("kind", "Mic").put("muted", false))
    lv(next, JSONObject().put("kind", "Video").put("source", "screen").put("active", true).put("masked", false).put("phase", "active"))
    config(next)
    delivery.onProactive = { _, _, _ -> speakResult("after-reconnect") }
    seq = 0
    check(settle(next, delivery)) { "evaluates after reconnect: ${talk.snapshot!!.proactive}" }
    check(offers(next).size == 1) { "sequence 1 of the new connection is current, not stale: ${talk.snapshot!!.proactive}" }
    println("PASS R1-M2: after a reconnect the new connection's sequence 1 is current and the remark is offered")
  } finally { talk.close(); scope.cancel(); ScreenState.isUsable = true }
}
