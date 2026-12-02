// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

fun main() {
    val config = RecordingConfig()
    check(config.segmentSeconds == 300)
    check(config.maxBytes == 500L * 1024 * 1024)
    check(!config.autoTranscribe)
    check(RecordingPolicy.PRE_ROLL_BYTES == 48_000)
    check(!RecordingPolicy.segmentComplete(4_799_999, config))
    check(RecordingPolicy.segmentComplete(4_800_000, config))
    check(runCatching { RecordingConfig(segmentSeconds = 0) }.isFailure)
    check(runCatching { RecordingConfig(maxBytes = Long.MAX_VALUE) }.isFailure)
    fun reason(manual: Boolean = false, enabled: Boolean = true, busy: Boolean = false, call: Boolean = false,
               battery: Int = 100, charging: Boolean = false, saver: Boolean = false) =
        RecordingPolicy.pauseReason(manual, enabled, busy, call, battery, charging, saver)
    check(reason() == null)
    check(reason(manual = true, busy = true, call = true) == "USER_PAUSED")
    check(reason(manual = true) == "USER_PAUSED")
    check(reason(enabled = false) == "POLICY_DISABLED")
    check(reason(busy = true) == "RESOURCE_BUSY")
    check(reason(call = true) == "CALL_IN_PROGRESS")
    check(reason(battery = 14) == "LOW_POWER")
    check(reason(battery = 15) == null)
    check(reason(battery = 14, charging = true) == null)
    check(reason(charging = true, saver = true) == "LOW_POWER")
    for (method in listOf("recording/start", "recording/resume", "recording/list", "recording/read", "recording/transcribe", "recording/delete", "recording/configure")) {
        check(RecordingPolicy.accessError(true, false, method) == "UNLOCK_REQUIRED")
        check(RecordingPolicy.accessError(false, true, method) == "PERMISSION_DENIED")
        check(RecordingPolicy.accessError(true, true, method) == null)
    }
    check(RecordingPolicy.accessError(true, false, "recording/status") == null)
    check(RecordingPolicy.accessError(true, false, "recording/stop") == null)
    check(RecordingPolicy.accessError(false, true, "recording/status") == "PERMISSION_DENIED")
    val gate = RecordingPolicy.VoiceGate()
    check(!gate.accept(0f))
    check(gate.accept(0.9f))
    repeat(14) { check(gate.accept(0f)) }
    check(!gate.accept(0f))
    gate.accept(1f); gate.reset(); check(!gate.accept(0f))
    val segments = listOf(RecordingPolicy.Stored("new", 4, 20), RecordingPolicy.Stored("old", 1, 10),
        RecordingPolicy.Stored("tie-b", 2, 20), RecordingPolicy.Stored("tie-a", 2, 10))
    check(RecordingPolicy.evictions(segments, 60).isEmpty())
    check(RecordingPolicy.evictions(segments, 45) == listOf("old", "tie-a"))
    check(RecordingPolicy.evictions(segments, 0) == listOf("old", "tie-a", "tie-b", "new"))
    val session = RecordingSession()
    check(!session.snapshot().enabled)
    val first = session.start().generation
    check(session.current(first))
    check(reason(call = true) == "CALL_IN_PROGRESS" && session.current(first))
    check(reason() == null && session.current(first))
    check(reason(busy = true) == "RESOURCE_BUSY" && session.current(first))
    check(reason() == null && session.current(first))
    session.pause()
    check(!session.current(first))
    check(session.start().manuallyPaused) // repeated start cannot erase a manual pause
    session.resume()
    check(session.current(first))
    session.stop()
    check(!session.current(first))
    val second = session.start().generation
    check(first != second && !session.current(first))
    println("RecordingPolicyTest passed")
}
