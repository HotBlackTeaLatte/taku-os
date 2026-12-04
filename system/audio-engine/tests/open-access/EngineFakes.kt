// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Stands in for the broker socket: records every forwarded request and answers with a settings snapshot. */
class EngineConfig {
    companion object {
        val requests = ArrayList<JSONObject>()
        internal var proactive = LiveProactiveConfig()
        var imageModelConfigured = true
        fun control(request: JSONObject): JSONObject {
            requests.add(JSONObject(request.toString()))
            if (request.optString("action") == "configureLiveProactive") {
                val change = JSONObject(request.toString()).apply { remove("op"); remove("action") }
                proactive = LiveProactiveConfig.update(proactive, change)
            }
            return JSONObject().put("enabled", true).put("audioEnabled", true).put("systemRevision", 1).put("audioRevision", requests.size)
                .put("reading", JSONObject()).put("dictation", JSONObject())
                .put("fal", JSONObject().put("configured", false).put("masked", JSONObject.NULL).put("model", "m")
                    .put("models", JSONArray()).put("realtimeAvailable", false).put("error", JSONObject.NULL))
                .put("live", JSONObject().put("profileId", AudioProfiles.LIVE_MOSS).put("configured", true)
                    .put("gemini", JSONObject().put("configured", false).put("masked", JSONObject.NULL).put("error", JSONObject.NULL))
                    .put("standby", AudioLiveStandby().toJson()).put("proactive", proactive.json())
                    .put("imageModelConfigured", imageModelConfigured))
        }
    }
}
internal object AlwaysOnWake {
    var armed = false
    var state = "off"
    fun effectiveState(enabled: Boolean) = "off"
    fun locked(context: Context) = false
    fun visible(context: Context) = true
    fun requireForeground() {}
    fun pauseResume(context: Context, pause: Boolean) {}
    fun control(context: Context, enabled: Boolean) {}
}
/** recording/ methods have their own host test (RecordingAccessTest); this one only covers `settings`. */
internal object RecordingAccess {
    fun decode(arg: String?) = JSONObject()
    fun execute(context: Context, method: String, input: JSONObject, trusted: Boolean): JSONObject = error("recording not under test")
}
internal class DictationResolver(private val context: Context) {
    fun inspect(snapshot: JSONObject) = DictationSettingsView(null, null, null, null, true, null, emptyList())
}
internal fun DictationSettingsView.toJson(): JSONObject = JSONObject().put("isDefault", isDefault)
/** The real transition log is file backed; the provider's `live` method is not under test here. */
class LiveTransitionLog {
    fun read(): org.json.JSONObject = org.json.JSONObject().put("entries", org.json.JSONArray())
    companion object { fun shared(context: Context) = LiveTransitionLog() }
}
