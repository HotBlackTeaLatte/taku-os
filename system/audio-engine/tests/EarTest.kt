// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

private fun check(condition: Boolean, label: String) { if(!condition) throw AssertionError(label) }

private class NoDriver : AudioDriver {
    lateinit var sink: AudioDriver.Sink
    override fun start(sink: AudioDriver.Sink) { this.sink = sink }
    override fun submit(index: Long, text: String) = Unit
    override fun finish() = Unit
    override fun close() { sink.released(true) }
    override fun live(command: LiveAudioCommand) = Unit
}

fun main() {
    // Reader → inference queue: bounded, oldest dropped, the gap is visible to the consumer.
    val queue = PcmFrameQueue(3)
    check(queue.push(byteArrayOf(1, 2)) && queue.push(byteArrayOf(3, 4)) && queue.push(byteArrayOf(5, 6)), "fits")
    check(!queue.push(byteArrayOf(7, 8)), "a full queue drops the oldest window")
    check(queue.dropped == 1L && queue.highWater == 3, "drop and depth are counted")
    val firstKept = queue.take(0)!!
    check(firstKept.data.toList() == listOf<Byte>(3, 4), "oldest kept window first")
    check(firstKept.gapBefore, "the gap is marked where it is: before the oldest kept window")
    check(!queue.take(0)!!.gapBefore && !queue.take(0)!!.gapBefore, "later windows are contiguous, including the newest")
    check(queue.take(0) == null, "empty")
    // A wake found well after a drop is whole: the newest windows carry no gap.
    val long = PcmFrameQueue(64)
    for (i in 0..64) long.push(byteArrayOf(i.toByte(), 0))
    val gaps = generateSequence { long.take(0) }.map { it.gapBefore }.toList()
    check(gaps.size == 64 && gaps.first() && gaps.drop(1).none { it }, "one dropped window marks only the first kept one: $gaps")
    // Several drops while the queue is empty after removal still mark the next pushed window.
    val tiny = PcmFrameQueue(1)
    tiny.push(byteArrayOf(1, 1)); tiny.push(byteArrayOf(2, 2))
    check(tiny.take(0)!!.gapBefore, "single-slot queue marks the replacement")
    val source = byteArrayOf(9, 9, 9, 9)
    queue.push(source, 2); source[0] = 0
    check(queue.take(0)!!.data.toList() == listOf<Byte>(9, 9), "push copies only count bytes")
    queue.push(byteArrayOf(1, 1)); queue.reset()
    val marker = queue.take(0)!!
    check(marker.reset && queue.size == 0, "reset discards audio and leaves one reset marker")
    var waited = System.nanoTime()
    check(queue.take(50) == null && System.nanoTime() - waited >= 40_000_000L, "take waits for audio up to its timeout")
    val producer = Thread { Thread.sleep(30); queue.push(byteArrayOf(4, 2)) }.also { it.start() }
    waited = System.nanoTime()
    check(queue.take(2_000)?.data?.toList() == listOf<Byte>(4, 2) && System.nanoTime() - waited < 1_500_000_000L, "a push wakes the consumer")
    producer.join()
    println("PASS Ear queue: audio-priority reader never blocks on inference; drops are counted and mark the gap")

    // Decision B: restored within the same boot, reminded (never armed) after a reboot.
    check(EarRestore.decide(false, 7, 7) == EarRestore.Decision.Off, "never armed")
    check(EarRestore.decide(true, 7, 7) == EarRestore.Decision.Restore, "same boot: process death restores")
    check(EarRestore.decide(true, 7, 8) == EarRestore.Decision.RearmRequired, "reboot requires the user")
    check(EarRestore.decide(true, -1, -1) == EarRestore.Decision.RearmRequired, "unknown boot count never restores")
    // The reminder appears once per boot until the user re-arms or turns wake off.
    val rearm = EarRestore.Decision.RearmRequired
    check(EarRestore.remind(rearm, -1, 8), "first boot after arming reminds")
    check(!EarRestore.remind(rearm, 8, 8), "a process restart in the same boot does not remind twice")
    check(EarRestore.remind(rearm, 8, 9), "an ignored reminder comes back after the next reboot")
    check(!EarRestore.remind(EarRestore.Decision.Off, -1, 9) && !EarRestore.remind(EarRestore.Decision.Restore, -1, 9), "nothing to remind")
    println("PASS Ear restore: killed process re-arms in the same boot; reboot asks the user again")

    // Hit cue follows the ringer and Do Not Disturb.
    check(WakeFeedback.cue(2, 1) == WakeFeedback.Cue.Tone, "normal ringer: short tone")
    check(WakeFeedback.cue(1, 1) == WakeFeedback.Cue.Vibrate, "vibrate mode: vibration only")
    check(WakeFeedback.cue(0, 1) == WakeFeedback.Cue.None, "silent: nothing")
    check(WakeFeedback.cue(2, 0) == WakeFeedback.Cue.Tone, "unknown filter does not silence")
    for(filter in 2..4) check(WakeFeedback.cue(2, filter) == WakeFeedback.Cue.None, "Do Not Disturb stays quiet: $filter")
    println("PASS wake hit cue: tone, vibration or nothing per ringer mode and Do Not Disturb")

    // Front-end counters: counts and timings only.
    EarDiagnostics.clear()
    EarDiagnostics.captureStarted("always_on")
    repeat(3) { EarDiagnostics.window(it == 0) }
    EarDiagnostics.keywordWindow(); EarDiagnostics.keywordMiss(); EarDiagnostics.keywordWindow()
    EarDiagnostics.dropped(2, 40); EarDiagnostics.queueDepth(10); EarDiagnostics.overrun()
    EarDiagnostics.hit("always_on", true, 1234L); EarDiagnostics.upgraded(850L)
    EarDiagnostics.upgradeFailed("NETWORK_FAILED"); EarDiagnostics.upgradeFailed("NETWORK_FAILED"); EarDiagnostics.attachFailed()
    val diag = EarDiagnostics.toJson()
    check(diag.getString("source") == "always_on", "source")
    check(diag.getJSONObject("vad").getLong("windows") == 3L && diag.getJSONObject("vad").getLong("speechWindows") == 1L, "vad windows")
    check(diag.getJSONObject("keyword").getLong("windows") == 2L && diag.getJSONObject("keyword").getLong("misses") == 1L &&
        diag.getJSONObject("keyword").getLong("hits") == 1L, "keyword windows, misses, hits")
    check(diag.getJSONObject("capture").getLong("droppedWindows") == 2L && diag.getJSONObject("capture").getInt("queueHighWater") == 40 &&
        diag.getJSONObject("capture").getLong("recordOverruns") == 1L, "capture health")
    val wake = diag.getJSONObject("wake")
    check(wake.getLong("hits") == 1L && wake.getLong("upgrades") == 1L && wake.getLong("lastUpgradeMs") == 850L &&
        wake.getLong("upgradeFailures") == 2L && wake.getLong("attachFailures") == 1L, "wake upgrade outcome")
    check(diag.getJSONObject("failureCodes").getLong("NETWORK_FAILED") == 2L && diag.getString("lastFailure") == "NETWORK_FAILED", "failure codes")
    val text = diag.toString()
    check(!text.contains("Taku") && !text.contains("transcript"), "no keyword text or content")
    println("PASS Ear diagnostics: VAD/KWS windows, hits, misses, drops, overruns and upgrade results without content")

    // Pronunciation presets: more readings, still only the two supported phrases.
    val encoded = WakeKeywords.encoded(WakeKeywords.defaults).lines()
    check(encoded.count { it.endsWith("@0") } == 6 && encoded.count { it.endsWith("@1") } == 6, "six readings per preset")
    check(encoded.contains("HH EY1 T AE1 K UW1 @0") && encoded.contains("h ēi t ā k ù @1"), "flat and Mandarin readings")
    check(encoded.distinct().size == encoded.size, "no duplicate readings")
    check(WakeKeywords.SCORE == 1.5f && WakeKeywords.THRESHOLD == 0.25f, "explicit sherpa defaults until device calibration")
    // The shipped bilingual model vocabulary (checked when a model pack has been prepared locally).
    val tokens = java.io.File("system/audio-engine/out/model-pack/kws/tokens.txt")
    if(tokens.isFile) {
        val vocabulary = tokens.readLines().map { it.substringBefore(' ') }.toSet()
        val missing = WakeKeywords.allTokens() - vocabulary
        check(missing.isEmpty(), "tokens missing from kws/tokens.txt: $missing")
        println("PASS wake presets: every token is in the prepared KWS vocabulary")
    }
    println("PASS wake presets: bilingual reading variants with explicit scoring")

    // A wake session opened by the engine is handed to Taku Agent once.
    val driver = NoDriver()
    val runtime = AudioRuntime { driver }
    val events = mutableListOf<AudioEvent>()
    val id = runtime.open("engine:wake", AudioRequest("LIVE_TALK", profileId = AudioProfiles.LIVE_MOSS, video = "none"), { events.add(it) }, "wake-1")
    driver.sink.ready()
    runCatching { runtime.live("10291:agent", id, LiveAudioCommand.Mute(true)) }.let { check(it.isFailure, "agent cannot command before attach") }
    runtime.transfer("engine:wake", "10291:agent", id)
    runtime.live("10291:agent", id, LiveAudioCommand.Mute(true))
    check(runCatching { runtime.live("engine:wake", id, LiveAudioCommand.Mute(false)) }.isFailure, "engine no longer owns it")
    check(runCatching { runtime.transfer("engine:wake", "other", id) }.isFailure, "transfer happens once")
    check(runtime.resources("10291:agent").ownedByCaller, "lease follows the new owner")
    runtime.disconnect("10291:agent")
    check(events.last().type == "Closed", "agent going away ends the session it attached")
    val second = runtime.open("engine:wake", AudioRequest("LIVE_TALK", profileId = AudioProfiles.LIVE_MOSS, video = "none"), { }, "wake-2")
    runtime.close("engine:wake", second)
    check(runCatching { runtime.transfer("engine:wake", "10291:agent", second) }.isFailure, "an ended session cannot be attached")
    println("PASS wake attach: engine-owned Live session moves to Taku Agent exactly once and ends with it")
    println("PASS EarTest")
}
