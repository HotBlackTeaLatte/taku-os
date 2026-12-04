// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.os.Binder
import org.json.JSONObject

/** Runs the real provider gate and AudioSettings decode for `settings` / configureLiveProactive. */
fun main() {
    val context = Context()
    val provider = AudioOpenAccessProvider().apply { this.context = context }
    val pm = context.packageManager
    val permissions = context.contentResolver
    val thirdParty = 10_123
    val platform = 10_200
    pm.packages[thirdParty] = arrayOf("com.example.thirdparty")
    pm.packages[platform] = arrayOf("org.agentos.example")
    pm.platformSigned.add("org.agentos.example")

    fun call(uid: Int, arg: String?): JSONObject {
        Binder.caller = uid
        return JSONObject(provider.call("settings", arg, null).getString("result")!!)
    }
    fun proactive(vararg pairs: Pair<String, Any>) =
        JSONObject().put("action", "configureLiveProactive").apply { pairs.forEach { (k, v) -> put(k, v) } }.toString()

    // An ordinary app without a taku.control grant is refused before anything reaches the broker.
    permissions.allowed = false
    var answer = call(thirdParty, proactive("style" to "off"))
    check(!answer.getBoolean("ok") && answer.getString("code") == "PERMISSION_DENIED") { "unauthorized caller refused: $answer" }
    check(EngineConfig.requests.isEmpty()) { "refused call must not reach the broker" }
    check(permissions.checks.single().contains("\"scope\":\"taku.control\"") && permissions.checks.single().contains("\"uid\":$thirdParty")) {
        "permission center consulted for taku.control: ${permissions.checks}"
    }
    answer = call(thirdParty, JSONObject().put("action", "read").toString())
    check(answer.getString("code") == "PERMISSION_DENIED" && EngineConfig.requests.isEmpty()) { "read also gated" }

    // With the grant, the same call forwards exactly the provided keys and returns live.proactive.
    permissions.allowed = true
    answer = call(thirdParty, proactive("style" to "companion", "cooldownSec" to 90))
    check(answer.getBoolean("ok")) { "granted caller accepted: $answer" }
    val forwarded = EngineConfig.requests.last()
    check(forwarded.keySet() == setOf("op", "action", "style", "cooldownSec")) { "only provided keys forwarded: $forwarded" }
    check(forwarded.getString("op") == "settings" && forwarded.getInt("cooldownSec") == 90)
    val live = answer.getJSONObject("result").getJSONObject("live")
    check(live.getJSONObject("proactive").similar(JSONObject().put("style", "companion").put("cooldownSec", 90)
        .put("dwellMs", 3000).put("maxPer10Min", 4))) { "updated live.proactive returned: $live" }
    check(live.getBoolean("imageModelConfigured")) { "imageModelConfigured surfaced" }

    // Shell, system and platform-signed callers do not need the Permission Center.
    permissions.allowed = false
    permissions.checks.clear()
    for (uid in listOf(0, 1000, 2000, platform)) {
        answer = call(uid, proactive("maxPer10Min" to 6))
        check(answer.getBoolean("ok")) { "trusted uid $uid accepted: $answer" }
    }
    check(permissions.checks.isEmpty()) { "trusted callers skip the Permission Center" }
    check(EngineConfig.proactive == LiveProactiveConfig("companion", 90, 3000, 6))

    // Strict partial-update rules apply on the provider boundary too; nothing invalid is forwarded.
    val before = EngineConfig.requests.size
    val invalid = listOf(
        proactive(), proactive("style" to "loud"), proactive("style" to 1), proactive("cooldownSec" to 14), proactive("cooldownSec" to 301),
        proactive("cooldownSec" to "45"), proactive("cooldownSec" to 45.5), proactive("dwellMs" to 1499), proactive("dwellMs" to 8001),
        proactive("maxPer10Min" to 0), proactive("maxPer10Min" to 13), proactive("maxPer10Min" to true), proactive("extra" to 1),
        proactive("style" to "off", "enabled" to false), JSONObject().put("action", "configureLiveProactive").put("style", JSONObject.NULL).toString(),
    )
    for (arg in invalid) {
        answer = call(2000, arg)
        check(answer.getString("code") == "INVALID_ARGUMENT") { "rejected $arg: $answer" }
    }
    check(EngineConfig.requests.size == before) { "invalid requests never reach the broker" }
    answer = call(2000, proactive("dwellMs" to 5000.0))
    check(answer.getBoolean("ok") && EngineConfig.requests.last().get("dwellMs") == 5000) { "whole-valued decimal normalised to an integer" }
    check(AudioSettings.decode(proactive("style" to "off")) == AudioSettingsCommand.ConfigureLiveProactive(style = "off"))
    println("PASS AudioOpenAccessProviderTest: configureLiveProactive is gated by taku.control and validated before the broker")

    // `live` / `ear`: the wake front-end counters, under the same caller rule; unknown views are refused.
    fun live(uid: Int, arg: String?): JSONObject {
        Binder.caller = uid
        return JSONObject(provider.call("live", arg, null).getString("result")!!)
    }
    EarDiagnostics.clear()
    EarDiagnostics.hit("always_on", true, 99L)
    permissions.allowed = false
    answer = live(thirdParty, "ear")
    check(!answer.getBoolean("ok") && answer.getString("code") == "PERMISSION_DENIED") { "ear needs taku.control: $answer" }
    permissions.allowed = true
    answer = live(thirdParty, "ear")
    check(answer.getBoolean("ok")) { "granted caller reads ear: $answer" }
    val ear = answer.getJSONObject("result")
    check(ear.getJSONObject("ear").getJSONObject("wake").getLong("hits") == 1L && ear.getJSONObject("wake").has("state")) { "ear counters and wake state: $ear" }
    check(live(2000, "transitions").getJSONObject("result").has("wake")) { "transitions view unchanged" }
    for (arg in listOf(null, "", "counters")) check(live(2000, arg).getString("code") == "INVALID_ARGUMENT") { "unknown live view $arg" }
    println("PASS AudioOpenAccessProviderTest: live ear exposes wake front-end counters behind taku.control")
}
