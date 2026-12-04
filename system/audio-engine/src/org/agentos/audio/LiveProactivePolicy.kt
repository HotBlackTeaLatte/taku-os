// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject

/**
 * Authoritative `liveProactive` settings (Taku Audio `audio-settings.json`), the same values the GUI,
 * `content://org.agentos.audio.open-access` and the Live voice tool read and write. Only an unlocked
 * Live Talk that is sharing the screen ever uses them.
 */
internal data class LiveProactiveConfig(
    /** `off`, `helpful` (default) or `companion`. */
    val style: String = "helpful",
    /** Minimum seconds between two spoken remarks; doubles per ignored remark up to [MAX_COOLDOWN_SEC]. */
    val cooldownSec: Int = 45,
    /** How long the shared screen must stay still before it is evaluated. */
    val dwellMs: Int = 3000,
    /** Spoken remarks allowed in any sliding ten minutes. */
    val maxPer10Min: Int = 4,
) {
    val enabled get() = style != "off"
    fun json(): JSONObject = JSONObject().put("style", style).put("cooldownSec", cooldownSec).put("dwellMs", dwellMs).put("maxPer10Min", maxPer10Min)

    companion object {
        val STYLES = listOf("off", "helpful", "companion")
        val COOLDOWN_RANGE = 15..300
        val DWELL_RANGE = 1500..8000
        val MAX_RANGE = 1..12
        const val MAX_COOLDOWN_SEC = 300
        val KEYS = setOf("style", "cooldownSec", "dwellMs", "maxPer10Min")

        /** A stored or pushed value; anything malformed falls back to the defaults as a whole. */
        fun from(value: JSONObject?): LiveProactiveConfig {
            value ?: return LiveProactiveConfig()
            val style = value.opt("style") as? String
            val cooldown = (value.opt("cooldownSec") as? Number)?.takeIf { it.toDouble() == it.toInt().toDouble() }?.toInt()
            val dwell = (value.opt("dwellMs") as? Number)?.takeIf { it.toDouble() == it.toInt().toDouble() }?.toInt()
            val max = (value.opt("maxPer10Min") as? Number)?.takeIf { it.toDouble() == it.toInt().toDouble() }?.toInt()
            if (style !in STYLES || cooldown !in COOLDOWN_RANGE || dwell !in DWELL_RANGE || max !in MAX_RANGE) return LiveProactiveConfig()
            return LiveProactiveConfig(style!!, cooldown!!, dwell!!, max!!)
        }

        /**
         * Applies a partial update strictly: only [KEYS], each of the right type and range, at least one.
         * Throws INVALID_ARGUMENT without changing anything otherwise.
         */
        fun update(current: LiveProactiveConfig, change: JSONObject): LiveProactiveConfig {
            fun invalid(message: String): Nothing = throw AudioFailure("INVALID_ARGUMENT", message)
            val keys = change.keys().asSequence().toList()
            if (keys.isEmpty()) invalid("Provide style, cooldownSec, dwellMs or maxPer10Min")
            keys.firstOrNull { it !in KEYS }?.let { invalid("Unknown liveProactive field: $it") }
            fun int(name: String, range: IntRange, fallback: Int): Int {
                if (!change.has(name)) return fallback
                val n = change.opt(name) as? Number ?: invalid("$name must be an integer")
                if (n.toDouble() != n.toInt().toDouble() || n.toInt() !in range) invalid("$name must be an integer in ${range.first}..${range.last}")
                return n.toInt()
            }
            val style = if (change.has("style")) (change.opt("style") as? String)?.takeIf { it in STYLES } ?: invalid("style must be off, helpful or companion") else current.style
            return LiveProactiveConfig(style, int("cooldownSec", COOLDOWN_RANGE, current.cooldownSec),
                int("dwellMs", DWELL_RANGE, current.dwellMs), int("maxPer10Min", MAX_RANGE, current.maxPer10Min))
        }
    }
}

/** The engine's current `liveProactive` snapshot, replaced whenever the configuration service pushes one. */
internal object LiveProactivePolicy {
    @Volatile var current = LiveProactiveConfig()
}
