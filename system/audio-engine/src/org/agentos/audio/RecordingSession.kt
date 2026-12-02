// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * User-controlled recording session state. No persisted state can restart capture after process
 * death or reboot. Temporary interruptions never override an explicit Stop or manual pause.
 */
internal class RecordingSession {
    data class Snapshot(val enabled: Boolean, val manuallyPaused: Boolean, val generation: Long)
    private var generation = 0L
    private var enabled = false
    private var paused = false

    @Synchronized fun start(): Snapshot {
        if (!enabled) {
            generation++
            enabled = true
            paused = false
        }
        return snapshot()
    }
    @Synchronized fun stop(): Snapshot {
        if (enabled) generation++
        enabled = false
        paused = false
        return snapshot()
    }
    @Synchronized fun pause(): Snapshot {
        if (enabled) paused = true
        return snapshot()
    }
    @Synchronized fun resume(): Snapshot {
        if (enabled) paused = false
        return snapshot()
    }
    @Synchronized fun snapshot() = Snapshot(enabled, paused, generation)
    @Synchronized fun current(token: Long) = enabled && !paused && token == generation
}
