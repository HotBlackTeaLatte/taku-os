// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * User-controlled recording session state. No persisted state can restart capture after process
 * death or reboot. Temporary interruptions never override an explicit Stop or manual pause.
 */
internal class RecordingSession {
    data class Snapshot(val enabled: Boolean, val manuallyPaused: Boolean, val generation: Long, val lastStopReason: String?) {
        /** An enabled, unpaused session owns the passive microphone; wake listening yields to it. */
        val claimsMicrophone get() = enabled && !manuallyPaused
    }
    private var generation = 0L
    private var enabled = false
    private var paused = false
    private var lastStopReason: String? = null

    @Synchronized fun start(): Snapshot {
        if (!enabled) {
            generation++
            enabled = true
            paused = false
            lastStopReason = null
        }
        return snapshot()
    }
    @Synchronized fun stop(reason: String? = null): Snapshot {
        if (enabled) { generation++; lastStopReason = reason }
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
    @Synchronized fun snapshot() = Snapshot(enabled, paused, generation, lastStopReason)
    @Synchronized fun current(token: Long) = enabled && !paused && token == generation
}

/** Resource claims are independent: only release of the final owner can wake a paused worker. */
internal class RecordingBusyOwners(private val onReleased: () -> Unit = {}) {
    private val owners = mutableSetOf<Any>()
    @Synchronized fun busy() = owners.isNotEmpty()
    @Synchronized fun set(owner: Any, value: Boolean): Boolean {
        val before = owners.isNotEmpty()
        if (value) owners.add(owner) else owners.remove(owner)
        val released = before && owners.isEmpty()
        if (released) onReleased()
        return released
    }
}

/** The worker's transition logic, with Android I/O supplied by the caller. */
internal class RecordingRunController(
    private val session: RecordingSession,
    private val token: Long,
    private val releaseMicrophone: () -> Unit,
    private val resetInput: () -> Unit,
    private val seal: () -> Unit,
    private val failure: (String) -> Unit,
) {
    fun pauseReason(policy: Boolean, busy: Boolean, call: Boolean, battery: Int, charging: Boolean, saver: Boolean): String? =
        if (!policy) "POLICY_UNAVAILABLE"
        else RecordingPolicy.pauseReason(session.snapshot().manuallyPaused, true, busy, call, battery, charging, saver)

    fun prepare(reason: String?, interrupted: Boolean): Boolean {
        if (reason != null || interrupted) {
            if (reason != null) releaseMicrophone()
            resetInput()
            seal()
        }
        return reason == null && session.current(token)
    }

    fun checkDeadline(samples: Long, silentMs: Long, wallMs: Long, config: RecordingConfig) {
        if (RecordingPolicy.shouldSeal(samples, silentMs, wallMs, config)) seal()
    }

    fun captured(count: Int): Boolean {
        if (count < 0) { failure("CAPTURE_FAILED"); return false }
        return true
    }
}
