package org.agentos.agent.home.assistant

import org.json.JSONObject

/**
 * Scopes for `content://org.agentos.agent.home-assistant`, matching the Agent gateway
 * (`AgentOpenAccessPolicy`): `taku.control` covers showing and hiding the home entry and island.
 * Anything that sends to the Agent, captures the screen, records audio, speaks, stops work or
 * reads conversation content needs `taku.root`. Methods missing from [CONTROL_METHODS], including
 * future ones, default to `taku.root`.
 */
internal object HomeAssistantAccess {
  const val CONTROL = "taku.control"
  const val ROOT = "taku.root"

  private val CONTROL_METHODS = setOf(
    "assistant/get", "system/open", "assistant/hint", "assistant/expand", "assistant/collapse",
    "assistant/dismiss", "assistant/close-input", "assistant/open-conversation",
  )

  /**
   * Unparseable arguments fall back to the stricter scope. A call with `"content":true` asks
   * for the full session state and therefore needs `taku.root`; without it, a third-party
   * caller gets [uiState]. One Permission Center check per call either way.
   */
  fun requiredScope(method: String, params: JSONObject?): String = when {
    params != null && params.optBoolean("content", false) -> ROOT
    method in CONTROL_METHODS -> CONTROL
    method == "assistant/open" && params != null && params.optString("mode", "text") == "text" -> CONTROL
    else -> ROOT
  }

  private val UI_FIELDS = listOf(
    "entry", "expansionRequest", "islandRequest", "islandHost", "listeningHeaderHost", "sending", "abandoned",
    "hintExpanded", "voiceContinuous", "voicePaused", "holdZone", "threadId", "activityId", "buildingApp",
    "handoff", "revealPending", "working", "needsUser", "online", "error", "liveTalkDisclosure",
  )

  /**
   * The session state a control-only caller may read: visibility and progress, without the
   * draft, prompt, reply, steps, suggestions, transcripts, island text or task details.
   */
  fun uiState(full: JSONObject): JSONObject {
    val out = JSONObject()
    for (key in UI_FIELDS) if (full.has(key)) out.put(key, full.get(key))
    val turn = full.optJSONObject("turn")
    out.put("turn", turn?.let {
      JSONObject().put("turnId", it.opt("turnId")).put("active", it.opt("active")).put("failed", it.opt("failed"))
    } ?: JSONObject.NULL)
    val voice = full.optJSONObject("voice")
    out.put("voice", voice?.let {
      JSONObject().put("phase", it.opt("phase")).put("listening", it.opt("listening")).put("ready", it.opt("ready"))
    } ?: JSONObject.NULL)
    out.put("contentRedacted", true)
    return out
  }
}
