package org.agentos.agent.home

import com.android.systemui.taku.island.IslandPayload
import org.agentos.agent.home.island.LiveIslandCard
import org.json.JSONObject

private fun check(condition: Boolean, label: String) { if (!condition) throw AssertionError(label) }

/** The Live capsule must pass SystemUI's own island payload validator in every Live Talk state. */
fun main() {
  val taku = IslandPayload.Publisher("org.agentos.agent", true)
  val base = LiveIslandCard.View("active", muted = false, speech = false, playback = "stopped", input = null, output = null, task = null)
  val states = listOf(
    base,
    base.copy(speech = true, input = "What's the weather in Taipei?"),
    base.copy(playback = "speaking", output = "It is sunny, 24 degrees. ".repeat(80)),
    base.copy(muted = true),
    base.copy(task = "running"),
    base.copy(lifecycle = "connecting"),
    base.copy(lifecycle = "disconnected"),
    base.copy(input = "台北今天天氣如何？🌤".repeat(100)),
    base.copy(standby = "hot_standby"),
    base.copy(standby = "cold_standby"),
    base.copy(videoSource = "screen", videoActive = true),
    base.copy(videoSource = "camera", videoActive = true, muted = true),
    base.copy(videoSource = "screen", videoActive = false, videoMasked = true),
    base.copy(videoSource = "screen", videoActive = false, videoMasked = true, videoReason = "FLAG_SECURE"),
    base.copy(lifecycle = "connecting", connectionPhase = "reconnecting"),
    base.copy(lifecycle = "failed", error = "PROVIDER_BILLING"),
    base.copy(lifecycle = "failed", error = "PROVIDER_AUTH_FAILED"),
  )
  for (view in states) {
    val payload = LiveIslandCard.payload(view)
    val parsed = IslandPayload.parse(payload.toString(), taku)
    check(parsed.isValid, "valid payload for $view: ${parsed.error}")
    val status = payload.getJSONObject("compact").getJSONObject("b").getString("text")
    check(status.length in 1..16, "capsule text bound")
    val expanded = payload.getJSONObject("expanded")
    check(expanded.getString("template") == "basic", "Live never claims the reserved assistant card")
    check(expanded.getString("primaryAction") == LiveIslandCard.OPEN, "tap opens the conversation")
    val actions = expanded.getJSONArray("actions")
    check((0 until actions.length()).map(actions::getString) == LiveIslandCard.actions(view), "actions match")
  }
  check(LiveIslandCard.actions(base).contains(LiveIslandCard.MUTE), "an active session can pause the mic")
  check(!LiveIslandCard.actions(base.copy(lifecycle = "disconnected")).contains(LiveIslandCard.MUTE), "no mic toggle without a connection")
  check(LiveIslandCard.status(base.copy(standby = "cold_standby")) == "Standby", "standby capsule text")
  // R1-M1: sharing is always visible, even when muted or in standby; masked frames are not "sharing".
  check(LiveIslandCard.status(base.copy(videoSource = "screen", videoActive = true)) == "Sharing", "screen sharing shown")
  check(LiveIslandCard.status(base.copy(videoSource = "camera", videoActive = true, muted = true, standby = "hot_standby")) == "Camera", "camera shown before mute and standby")
  check(LiveIslandCard.title(base.copy(videoSource = "screen", videoActive = true)).contains("sharing screen"), "card title names sharing")
  check(LiveIslandCard.status(base.copy(videoSource = "screen", videoActive = false, videoMasked = true)) != "Sharing", "masked is not sharing")
  check(LiveIslandCard.status(base.copy(muted = true)) == "Muted" && LiveIslandCard.muteLabel(base.copy(muted = true)) == "Resume mic", "muted state")
  val listening = LiveIslandCard.payload(base).getJSONObject("compact").getJSONObject("a")
  check(listening.getString("type") == "animation" && listening.getString("name") == "ai-listening", "listening animation")
  check(LiveIslandCard.payload(base.copy(muted = true)).getJSONObject("compact").getJSONObject("a").getString("type") == "icon", "muted shows the Taku icon")
  check(!IslandPayload.parse(LiveIslandCard.payload(base).toString(), IslandPayload.Publisher("com.example", false)).isValid,
    "AI animations stay reserved for Taku Agent")
  check(LiveIslandCard.TAG != "taku-island" && LiveIslandCard.TAG.startsWith("taku-island"), "separate notification tag")
  JSONObject() // org.json is on the test classpath
  // CON-373 R10-M2: candidate, Hidden and card-switch cleanups cancel assistant cards but never the Live capsule.
  val active = listOf("taku-island:thread-1", "taku-island:activity-9", LiveIslandCard.TAG, "other-app", null)
  check(active.filter { LiveIslandCard.assistantCardCancellable(it) } == listOf("taku-island:thread-1", "taku-island:activity-9")) { "candidate/Hidden cleanup" }
  check(active.filter { LiveIslandCard.assistantCardCancellable(it, keep = "taku-island:thread-1") } == listOf("taku-island:activity-9")) { "card switch cleanup" }
  check(!LiveIslandCard.assistantCardCancellable(LiveIslandCard.TAG, keep = "taku-island:thread-1"))
  val locked = base.copy(locked = true, input = "private input", output = "private result", task = "private task")
  val safe = LiveIslandCard.payload(locked)
  check(IslandPayload.parse(safe.toString(), taku).isValid, "locked payload valid")
  check(!safe.toString().contains("private"), "locked card contains no captions or task details")
  check(LiveIslandCard.actions(locked) == listOf(LiveIslandCard.STOP), "locked card only offers stop")
  check(!safe.getJSONObject("expanded").has("tapAction"), "locked card cannot launch a chat")
  println("PASS LiveIslandCardTest: ${states.size} Live states pass IslandPayload, separate tag, actions and capsule text bounds")
}
