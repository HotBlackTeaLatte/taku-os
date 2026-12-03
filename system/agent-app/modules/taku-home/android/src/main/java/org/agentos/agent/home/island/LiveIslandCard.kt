package org.agentos.agent.home.island

import org.json.JSONArray
import org.json.JSONObject

/**
 * The island capsule that hosts Live Talk while its chat is off screen. It is a separate
 * notification ([TAG]) from the assistant card, so a text task and a live conversation never
 * replace each other. Pure JSON so host tests check it against SystemUI's `IslandPayload`.
 */
internal object LiveIslandCard {
  const val TAG = "taku-island:live"

  /**
   * Whether an assistant-card cleanup may cancel the island notification tagged [tag]: any `taku-island`
   * card except [keep] (the card being posted) and the Live capsule, which outlives assistant cards and
   * is removed only when its Live Talk session ends.
   */
  fun assistantCardCancellable(tag: String?, keep: String? = null): Boolean =
    tag != null && tag.startsWith("taku-island") && tag != TAG && tag != keep
  const val OPEN = "live_open"
  const val MUTE = "live_mute"
  const val STOP = "live_stop"

  data class View(
    val lifecycle: String,
    val muted: Boolean,
    val speech: Boolean,
    val playback: String,
    val input: String?,
    val output: String?,
    val task: String?,
    val standby: String = "active",
    /** Shared video: `none`, `screen` or `camera`; [videoMasked] means frames are withheld. */
    val videoSource: String = "none",
    val videoActive: Boolean = false,
    val videoMasked: Boolean = false,
    val videoReason: String? = null,
    val connectionPhase: String = "connected",
    val error: String? = null,
    val locked: Boolean = false,
  ) {
    /** The screen or camera is being sent right now; the capsule must always say so (D1). */
    val sharing get() = !locked && videoActive && !videoMasked && videoSource != "none"
  }

  /** Short capsule text (SystemUI allows 1–16 characters). */
  fun status(view: View): String = when {
    view.lifecycle == "connecting" && view.connectionPhase == "reconnecting" -> "Reconnecting"
    view.lifecycle == "connecting" -> "Connecting"
    view.lifecycle == "disconnected" || view.lifecycle == "failed" -> "Disconnected"
    view.sharing -> if (view.videoSource == "camera") "Camera" else "Sharing"
    view.muted -> "Muted"
    view.standby != "active" -> "Standby"
    view.playback == "speaking" -> "Speaking"
    view.speech -> "Listening"
    else -> "Live"
  }

  fun title(view: View): String = when {
    view.lifecycle == "connecting" && view.connectionPhase == "reconnecting" -> "Taku Live · reconnecting"
    view.lifecycle == "disconnected" || view.lifecycle == "failed" -> "Taku Live disconnected"
    view.sharing -> if (view.videoSource == "camera") "Taku Live · camera on" else "Taku Live · sharing screen"
    view.videoMasked && view.videoReason == "FLAG_SECURE" -> "Taku Live · protected screen"
    view.muted -> "Taku Live · microphone paused"
    else -> "Taku Live"
  }

  /** The latest spoken caption, else the delegated task state, else a hint. */
  fun body(view: View): String = when {
    view.locked && view.lifecycle in setOf("failed", "disconnected") ->
      "Live Talk unavailable (${view.error ?: "ENGINE_UNAVAILABLE"}). Unlock to check Taku Audio."
    view.locked -> "Voice only while locked. Unlock to view the conversation."
    view.lifecycle == "connecting" && view.connectionPhase == "reconnecting" -> "Reconnecting to Live Talk…"
    view.lifecycle == "disconnected" || view.lifecycle == "failed" -> when (view.error) {
      "PROVIDER_BILLING" -> "Insufficient Live credits. Open Taku Audio to check your account."
      "PROVIDER_AUTH_FAILED" -> "Live API key was rejected. Open Taku Audio to update your key."
      "PROVIDER_NOT_CONFIGURED" -> "Add a key for the selected Live provider in Taku Audio."
      "POLICY_DISABLED", "POLICY_REVOKED" -> "Voice AI is paused. Enable it in Taku Audio."
      "FOREGROUND_REQUIRED" -> "Android could not start the microphone. Open Taku Audio and retry."
      "DEVICE_LOCKED" -> "Unlock the phone or enable Keep listening when locked in Taku Audio."
      else -> "Open the conversation to reconnect."
    }
    view.videoMasked && view.videoReason == "FLAG_SECURE" -> "Screen sharing is paused for protected content."
    view.videoReason == "NETWORK_THROTTLED" && !view.videoActive -> "Video paused due to slow network; audio continues."
    view.sharing && view.input.isNullOrBlank() && view.output.isNullOrBlank() ->
      if (view.videoSource == "camera") "Taku sees your camera. Open the conversation to stop." else "Taku sees your screen. Open the conversation to stop."
    !view.output.isNullOrBlank() && view.playback == "speaking" -> view.output
    !view.input.isNullOrBlank() -> view.input
    !view.output.isNullOrBlank() -> view.output
    view.task != null -> "Task ${view.task}"
    view.muted -> "Resume the microphone to keep talking."
    view.standby == "cold_standby" -> "Standing by. Speak to continue."
    else -> "Keep talking while you use other apps."
  }

  /** Action ids in display order; resume is offered only when the session can still talk. */
  fun actions(view: View): List<String> =
    if (view.locked) listOf(STOP) else if (view.lifecycle == "active") listOf(OPEN, MUTE, STOP) else listOf(OPEN, STOP)

  fun muteLabel(view: View) = if (view.muted) "Resume mic" else "Pause mic"

  fun payload(view: View): JSONObject {
    val listening = view.lifecycle == "active" && !view.muted
    val body = bounded(body(view), 600)
    return JSONObject().put("version", 2).put("timeoutS", 28800)
      .put("compact", JSONObject()
        .put("a", if (listening) JSONObject().put("type", "animation").put("name", "ai-listening")
          else JSONObject().put("type", "icon").put("pic", "taku"))
        .put("b", JSONObject().put("type", "text").put("text", status(view))))
      .put("expanded", JSONObject().put("template", "basic").put("title", title(view))
        .put("body", body).put("actions", JSONArray(actions(view)))
        .apply { if (!view.locked) put("primaryAction", OPEN).put("tapAction", OPEN) })
  }

  private fun bounded(value: String, count: Int) =
    value.substring(0, value.offsetByCodePoints(0, minOf(count, value.codePointCount(0, value.length))))
}
