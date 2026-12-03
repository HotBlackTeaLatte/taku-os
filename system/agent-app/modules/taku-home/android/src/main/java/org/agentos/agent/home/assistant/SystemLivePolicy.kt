package org.agentos.agent.home.assistant

import org.json.JSONObject

/** Admission uses the same authoritative snapshot as Taku Audio; the engine rechecks on open. */
internal object SystemLivePolicy {
  fun failure(settings: JSONObject, locked: Boolean): String? {
    if (!settings.optBoolean("enabled") || !settings.optBoolean("audioEnabled")) return "POLICY_DISABLED"
    val live = settings.optJSONObject("live") ?: return "CONFIG_UNAVAILABLE"
    if (locked && live.optJSONObject("standby")?.optBoolean("lockScreenWakeEnabled") != true) return "DEVICE_LOCKED"
    if (!live.optBoolean("configured")) return "PROVIDER_NOT_CONFIGURED"
    return null
  }

  fun message(code: String): String = when (code) {
    "DEVICE_LOCKED" -> "Unlock the phone or enable Keep listening when locked in Taku Audio."
    "POLICY_DISABLED", "POLICY_REVOKED" -> "Voice AI is paused. Enable it in Taku Audio."
    "PROVIDER_NOT_CONFIGURED" -> "Add a key for the selected Live provider in Taku Audio."
    "RESOURCE_BUSY" -> "Another recording is using the microphone. Stop it and retry."
    "FOREGROUND_REQUIRED" -> "Android could not start the Live microphone. Open Taku Audio and retry."
    "CONFIG_UNAVAILABLE" -> "Voice settings could not be read. Check Taku Audio and retry."
    else -> "Live Talk could not start ($code). Please retry."
  }
}
