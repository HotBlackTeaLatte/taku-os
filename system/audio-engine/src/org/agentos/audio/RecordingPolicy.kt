// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/** Shared recording limits. Durations are measured on the monotonic audio sample clock. */
internal data class RecordingConfig(
    val segmentSeconds: Int = 300,
    val maxBytes: Long = 500L * 1024 * 1024,
    val vad: Boolean = false,
    val autoTranscribe: Boolean = false,
) {
    init {
        require(segmentSeconds in 60..900)
        require(maxBytes in MIN_BYTES..MAX_BYTES)
    }
    companion object {
        const val MIN_BYTES = 10L * 1024 * 1024
        const val MAX_BYTES = 2L * 1024 * 1024 * 1024
    }
}

/** A user pause must never be cleared by the removal of a transient interruption. */
internal object RecordingPolicy {
    const val RATE = 16_000
    const val BIT_RATE = 32_000
    const val PRE_ROLL_BYTES = RATE * 2 * 3 / 2

    fun pauseReason(manual: Boolean, policyEnabled: Boolean, audioBusy: Boolean,
                    call: Boolean, batteryPercent: Int, charging: Boolean, powerSave: Boolean): String? = when {
        !policyEnabled -> "POLICY_DISABLED"
        manual -> "USER_PAUSED"
        call -> "CALL_IN_PROGRESS"
        audioBusy -> "RESOURCE_BUSY"
        powerSave || !charging && batteryPercent in 0..14 -> "LOW_POWER"
        else -> null
    }

    /** History and changes require a trusted caller and a currently unlocked device. */
    fun accessError(trusted: Boolean, unlocked: Boolean, method: String): String? = when {
        !trusted -> "PERMISSION_DENIED"
        !unlocked && method !in setOf("recording/status", "recording/stop", "recording/pause") -> "UNLOCK_REQUIRED"
        else -> null
    }

    /** A short speech hangover avoids clipping the ends of words; leading silence stays in preroll. */
    class VoiceGate {
        private var tail = 0
        fun accept(probability: Float): Boolean {
            if (probability >= 0.5f) tail = 15
            else if (tail > 0) tail--
            return tail > 0
        }
        fun reset() { tail = 0 }
    }

    data class Stored(val id: String, val startedAt: Long, val sizeBytes: Long)

    /** Oldest completed segments only. The active segment is never a rotation candidate. */
    fun evictions(segments: List<Stored>, maxBytes: Long): List<String> {
        require(maxBytes >= 0)
        require(segments.all { it.sizeBytes >= 0 })
        var total = segments.sumOf { it.sizeBytes }
        val remove = mutableListOf<String>()
        for (segment in segments.sortedWith(compareBy<Stored> { it.startedAt }.thenBy { it.id })) {
            if (total <= maxBytes) break
            remove.add(segment.id)
            total -= segment.sizeBytes
        }
        return remove
    }

    /** VAD may remove every subsequent frame; a completed conversation must still become visible. */
    fun shouldSeal(samples: Long, silentMs: Long, wallMs: Long, settings: RecordingConfig): Boolean =
        samples > 0 && (segmentComplete(samples, settings) ||
            settings.vad && (silentMs >= 30_000 || wallMs >= settings.segmentSeconds * 1000L))

    fun segmentComplete(samples: Long, settings: RecordingConfig): Boolean =
        samples >= settings.segmentSeconds.toLong() * RATE
}
