// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject

/** Two-level Live Talk standby: hot keeps the provider connection, cold closes it and listens locally. */
internal data class AudioLiveStandby(val enabled: Boolean = true, val hotTimeoutSec: Int = 15, val coldTimeoutSec: Int = 60,
    val lockScreenWakeEnabled: Boolean = true, val alwaysOnWake: Boolean = false, val wakeMode: String = "keyword",
    val keywords: List<String> = WakeKeywords.defaults) {
    fun toJson(): JSONObject = JSONObject().put("enabled", enabled).put("hotTimeoutSec", hotTimeoutSec)
        .put("coldTimeoutSec", coldTimeoutSec).put("lockScreenWakeEnabled", lockScreenWakeEnabled)
        .put("alwaysOnWake", alwaysOnWake).put("wakeMode", wakeMode).put("keywords", org.json.JSONArray(keywords))
    companion object {
        val HOT_RANGE = 5..120
        val COLD_RANGE = 15..600
        fun from(value: JSONObject?): AudioLiveStandby {
            value ?: return AudioLiveStandby()
            val hot = value.opt("hotTimeoutSec") as? Int
            val cold = value.opt("coldTimeoutSec") as? Int
            val enabled = value.opt("enabled") as? Boolean
            val lock = value.opt("lockScreenWakeEnabled") as? Boolean
            if (hot == null || cold == null || enabled == null || lock == null || hot !in HOT_RANGE || cold !in COLD_RANGE) return AudioLiveStandby()
            return AudioLiveStandby(enabled, hot, cold, lock, value.opt("alwaysOnWake") as? Boolean ?: false,
                value.optString("wakeMode", "keyword").takeIf { it in setOf("keyword", "speech") } ?: "keyword",
                WakeKeywords.parse(value.optJSONArray("keywords")) ?: WakeKeywords.defaults)
        }
    }
}

/**
 * Fixed-size ring of the most recent PCM16 bytes, written without allocating. In cold standby it
 * holds the last [capacity] bytes (1.5 s at 16 kHz mono) so the words that woke Live Talk are
 * replayed to the provider once it reconnects.
 */
internal class PcmRingBuffer(val capacity: Int = 48_000) {
    private val data = ByteArray(capacity)
    private var start = 0
    var size = 0
        private set

    fun write(bytes: ByteArray, count: Int = bytes.size) {
        require(count in 0..bytes.size)
        var offset = maxOf(0, count - capacity)
        while(offset < count) {
            val end = (start + size) % capacity
            val chunk = minOf(count - offset, capacity - end)
            System.arraycopy(bytes, offset, data, end, chunk)
            offset += chunk
            val overflow = size + chunk - capacity
            if(overflow > 0) { start = (start + overflow) % capacity; size = capacity } else size += chunk
        }
    }

    /** The buffered bytes, oldest first, trimmed to whole 16-bit samples. */
    fun snapshot(): ByteArray {
        val count = size - size % 2
        val out = ByteArray(count)
        val first = minOf(count, capacity - start)
        System.arraycopy(data, start, out, 0, first)
        if(first < count) System.arraycopy(data, 0, out, first, count - first)
        return out
    }

    fun clear() { start = 0; size = 0 }
}

/**
 * When Live Talk moves between active, hot standby (provider connected, video paused) and cold
 * standby (provider disconnected, the phone listens locally). Pure so host tests cover it.
 */
internal object LiveStandbyPolicy {
    @Volatile var current = AudioLiveStandby()

    const val ACTIVE = "active"
    const val HOT = "hot_standby"
    const val COLD = "cold_standby"
    /** With the screen off or locked, Live Talk goes cold this long after the last activity. */
    const val LOCKED_COLD_MS = 10_000L
    const val LOW_BATTERY_PERCENT = 15

    /**
     * The state Live Talk should be in [quietMs] after its last activity. [busy] (speaking, a reply
     * playing, a tool call awaiting its result) keeps it active; cold standby also needs the wake
     * model ([coldAvailable]) and an allowed lock-screen wake when [locked].
     */
    fun next(state: String, settings: AudioLiveStandby, quietMs: Long, busy: Boolean, locked: Boolean, coldAvailable: Boolean): String {
        if(!settings.enabled || busy) return if(busy) ACTIVE else state
        val hotMs = if(locked) 0L else settings.hotTimeoutSec * 1000L
        val coldMs = if(locked) LOCKED_COLD_MS else hotMs + settings.coldTimeoutSec * 1000L
        val canCold = coldAvailable && (!locked || settings.lockScreenWakeEnabled)
        return when {
            canCold && quietMs >= coldMs -> COLD
            quietMs >= hotMs -> if(state == COLD) COLD else HOT
            else -> state
        }
    }

    /** Standby must end the session: battery under [LOW_BATTERY_PERCENT] while not charging, or battery saver. */
    fun mustEnd(batteryPercent: Int, charging: Boolean, powerSave: Boolean): Boolean =
        powerSave || !charging && batteryPercent in 0 until LOW_BATTERY_PERCENT

    /**
     * Counts consecutive speech windows from Silero VAD probabilities and a near-field energy gate;
     * wakes after [WAKE_MS] of confident speech.
     */
    class WakeDetector(private val windowMs: Int = 32) {
        private var speechMs = 0
        fun accept(probability: Float, rms: Double): Boolean {
            speechMs = if(probability >= SPEECH_PROBABILITY && rms >= NEAR_FIELD_RMS) speechMs + windowMs else 0
            return speechMs >= WAKE_MS
        }
        fun reset() { speechMs = 0 }
        companion object {
            const val WAKE_MS = 240
            const val SPEECH_PROBABILITY = 0.6f
            const val NEAR_FIELD_RMS = 300.0
        }
    }
}

/**
 * Supported pronunciation presets, not arbitrary text interpreted as model tokens. Each preset lists
 * the readings people actually use: American "TAH-koo", the flatter "TACK-oo", a reduced first
 * vowel, a final "-ko", and Mandarin readings of the name (塔酷 / 他酷). Every token exists in the
 * bilingual zipformer2 KWS vocabulary (`kws/tokens.txt`).
 */
internal object WakeKeywords {
    val defaults = listOf("Hey Taku", "嘿 Taku")
    private val tokens = mapOf(
        "Hey Taku" to listOf("HH EY1 T AA1 K UW0","HH EY1 T AA1 K UW1","HH EY1 T AE1 K UW0","HH EY1 T AE1 K UW1",
            "HH EY1 T AH0 K UW1","HH EY1 T AA1 K OW0"),
        "嘿 Taku" to listOf("h ēi T AA1 K UW0","h ēi T AA1 K UW1","h ēi T AE1 K UW1","h ēi T AE1 K UW0",
            "h ēi t ǎ k ù","h ēi t ā k ù"))
    /**
     * Sherpa's own defaults, set explicitly so they are one reviewed place to calibrate on a device
     * (recall against false wakes, locked and unlocked). A higher threshold wakes less often.
     */
    const val SCORE = 1.5f
    const val THRESHOLD = 0.25f
    /** Every token a preset uses, for vocabulary checks against the shipped model. */
    fun allTokens(): Set<String> = tokens.values.flatten().flatMap { it.split(' ') }.toSet()
    fun parse(value: org.json.JSONArray?): List<String>? {
        if(value == null || value.length() !in 1..defaults.size) return null
        val words = List(value.length()) { value.opt(it) as? String ?: return null }
        return words.takeIf { it.distinct().size == it.size && it.all(defaults::contains) }
    }
    fun encoded(words: List<String>) = words.flatMap { word -> tokens.getValue(word).map { it + " @" + defaults.indexOf(word) } }.joinToString("\n")
}

/** Decode only during near-field speech and a bounded tail (KWS needs trailing blanks). */
internal class KeywordWindow(private val tailWindows: Int = 32) {
    private var remaining = 0
    enum class Feed { Skip, Start, Continue, Reset }
    fun next(speech: Boolean): Feed {
        if(speech) {
            val first = remaining == 0
            remaining = tailWindows
            return if(first) Feed.Start else Feed.Continue
        }
        if(remaining == 0) return Feed.Skip
        remaining--
        return if(remaining == 0) Feed.Reset else Feed.Continue
    }
    fun reset() { remaining = 0 }
}

/** Admission decisions for the service's always-on wake polling. */
internal object AlwaysOnWakePolicy {
    fun displayState(preference: Boolean, armed: Boolean, state: String): String =
        if(armed) state else if(preference) "rearm_required" else "off"

    fun canConfigure(armed: Boolean, settingsForeground: Boolean): Boolean = armed || settingsForeground

    fun block(paused: Boolean, visible: Boolean, configured: Boolean, enabled: Boolean, providerReady: Boolean,
        lockAllowed: Boolean, locked: Boolean, batteryPercent: Int, charging: Boolean, saver: Boolean,
        leaseBusy: Boolean, recording: Boolean, call: Boolean, media: Boolean, aec: Boolean): String? = when {
        paused -> "paused"
        !visible -> "permission_unavailable"
        !configured -> "configuration_unavailable"
        !enabled -> "disabled"
        !providerReady -> "provider_unavailable"
        !lockAllowed && locked -> "locked"
        LiveStandbyPolicy.mustEnd(batteryPercent, charging, saver) -> "battery"
        leaseBusy -> "audio_busy"
        // Local recording is a visible, user-confirmed capture. One passive recorder at a time:
        // wake listening pauses while recording claims the microphone and resumes after it stops.
        recording -> "recording"
        call -> "call"
        media -> "media"
        !aec -> "aec_unavailable"
        else -> null
    }

    // Environmental yields are not user pauses; reconcile against current conditions.
    fun retryState(reason: String): String? = when(reason) {
        "CALL", "MEDIA", "BATTERY_LOW", "DEVICE_LOCKED", "WAKE_REVOKED", "RECORDING" -> null
        "VAD_UNAVAILABLE", "KWS_UNAVAILABLE" -> "model_unavailable"
        else -> "capture_failed"
    }
}

/** Short, process-local wake handoff. Never discard the start of an accepted command or send a
 * partial command on overflow/revocation; fail the handoff instead. */
internal class WakeAudioBuffer(initial: ByteArray, private val capacity: Int = 48_000 + 8 * 32_000) {
    private val data=ByteArray(capacity)
    private var size=0
    private var valid=initial.size<=capacity
    init { if(valid) { initial.copyInto(data);size=initial.size } }
    @Synchronized fun append(bytes: ByteArray, count: Int = bytes.size): Boolean {
        require(count in 0..bytes.size && count%2==0)
        if(!valid || size+count>capacity) { invalidate();return false }
        bytes.copyInto(data,size,0,count);size+=count;return true
    }
    @Synchronized fun invalidate() { valid=false;data.fill(0,0,size);size=0 }
    @Synchronized fun take(): ByteArray? = if(!valid)null else data.copyOf(size).also { invalidate() }
}
