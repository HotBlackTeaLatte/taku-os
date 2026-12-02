// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

fun main() {
    val session = RecordingSession()
    val token = session.start().generation
    var release = 0
    var reset = 0
    var segments = 0
    var samples = 0L
    var wakes = 0
    val owners = RecordingBusyOwners { wakes++ }
    val controller = RecordingRunController(session, token, { release++ }, { reset++ },
        { if (samples > 0) { segments++; samples = 0 } }, { session.stop(it) })
    val config = RecordingConfig(segmentSeconds = 300, vad = true)
    fun step(policy: Boolean = true, call: Boolean = false, battery: Int = 100): Boolean =
        controller.prepare(controller.pauseReason(policy, owners.busy(), call, battery, false, false), false)
    check(step())
    samples = 120L * RecordingPolicy.RATE
    controller.checkDeadline(samples, 31_000, 151_000, config)
    check(segments == 1 && samples == 0L)
    check(step())
    samples = 300L * RecordingPolicy.RATE
    controller.checkDeadline(samples, 0, 300_000, config.copy(vad = false))
    check(segments == 2)
    samples = 1000
    check(!step(call = true) && release == 1 && segments == 3)
    check(step())
    samples = 1000
    check(!step(policy = false) && session.snapshot().enabled && segments == 4)
    check(step(policy = true))
    samples = 1000
    val a = Any(); val b = Any()
    owners.set(a, true); owners.set(b, true)
    check(!step() && segments == 5)
    owners.set(a, false); check(wakes == 0 && !step())
    session.pause()
    owners.set(b, false); check(wakes == 1 && !step())
    session.resume(); check(step())
    check(!step(battery = 14))
    check(step())
    samples = 1000
    check(controller.prepare(null, true) && segments == 6)
    check(!controller.captured(-6))
    check(!session.snapshot().enabled && session.snapshot().lastStopReason == "CAPTURE_FAILED")
    session.stop(); check(session.snapshot().lastStopReason == "CAPTURE_FAILED")
    val newer = session.start().generation
    check(newer != token && !controller.prepare(null, false))
    check(session.snapshot().lastStopReason == null)
    check(RecordingPolicy.shouldSeal(1, 0, 300_000, config))
    check(!RecordingPolicy.shouldSeal(1, 31_000, 300_000, config.copy(vad = false)))
    println("RecordingRunControllerTest passed: sealing, broker loss, call/busy/power, manual pause, wake owners, failure and generation")
}
