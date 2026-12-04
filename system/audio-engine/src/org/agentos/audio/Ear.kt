// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject

/**
 * Bounded hand-off from the Ear's audio-priority reader thread to its inference thread. The reader
 * never blocks on Silero VAD or keyword decoding: when inference falls behind, the oldest window is
 * dropped and the next one is marked [Frame.gapBefore], so a wake command being collected is failed
 * instead of being sent with a hole in it.
 */
internal class PcmFrameQueue(private val capacity: Int) {
    /** [gapBefore]: audio immediately before this frame was dropped, so it does not continue the previous one. */
    class Frame(val data: ByteArray, val count: Int, var gapBefore: Boolean, val reset: Boolean = false)
    private val lock = Object()
    private val frames = ArrayDeque<Frame>()
    private var gap = false
    var dropped = 0L
        private set
    var highWater = 0
        private set

    init { require(capacity > 0) }

    /**
     * Queues a copy of [count] bytes. Returns false when an older window had to be dropped; the gap is
     * marked on the oldest window still queued, the first one that no longer follows its predecessor.
     */
    fun push(data: ByteArray, count: Int = data.size): Boolean = synchronized(lock) {
        require(count in 0..data.size)
        var kept = true
        while (frames.size >= capacity) {
            frames.removeFirst(); dropped++; kept = false
            val head = frames.firstOrNull()
            if (head != null) head.gapBefore = true else gap = true
        }
        frames.addLast(Frame(data.copyOf(count), count, gap))
        gap = false
        if (frames.size > highWater) highWater = frames.size
        lock.notifyAll()
        kept
    }

    /** Discards queued audio and tells the consumer to reset its detectors (a new recorder started). */
    fun reset() = synchronized(lock) {
        frames.clear(); gap = false
        frames.addLast(Frame(ByteArray(0), 0, gapBefore = false, reset = true))
        lock.notifyAll()
    }

    /** Wakes a waiting [take] so the consumer can re-check whether the producer has finished. */
    fun wake() = synchronized(lock) { lock.notifyAll() }

    fun take(timeoutMs: Long): Frame? = synchronized(lock) {
        if (frames.isEmpty() && timeoutMs > 0) lock.wait(timeoutMs)
        frames.removeFirstOrNull()
    }

    val size: Int get() = synchronized(lock) { frames.size }
}

/**
 * Whether always-on wake comes back by itself. Decision B (CON-473): an armed Ear that lost its
 * process in the same boot is restored; after a reboot the user has to enable it again, and is
 * reminded to.
 */
internal object EarRestore {
    enum class Decision { Off, Restore, RearmRequired }

    /** [currentBoot] is `Settings.Global.BOOT_COUNT`; an unknown count (-1) never restores. */
    fun decide(armed: Boolean, armedBoot: Int, currentBoot: Int): Decision = when {
        !armed -> Decision.Off
        currentBoot >= 0 && armedBoot == currentBoot -> Decision.Restore
        else -> Decision.RearmRequired
    }

    /**
     * The reminder is shown once per boot while re-enabling is still wanted. The arm record itself is
     * kept until the user re-arms (new boot) or turns wake off, so ignoring a reminder and rebooting
     * again reminds again.
     */
    fun remind(decision: Decision, remindedBoot: Int, currentBoot: Int): Boolean =
        decision == Decision.RearmRequired && (currentBoot < 0 || remindedBoot != currentBoot)
}

/** The local cue played the moment the wake word is heard, before the provider has connected. */
internal object WakeFeedback {
    enum class Cue { None, Vibrate, Tone }

    /**
     * [ringerMode] is `AudioManager.RINGER_MODE_*` (0 silent, 1 vibrate, 2 normal); [interruptionFilter]
     * is `NotificationManager.INTERRUPTION_FILTER_*` (0 unknown, 1 all). Do Not Disturb and silent
     * mode stay quiet; vibrate mode only vibrates.
     */
    fun cue(ringerMode: Int, interruptionFilter: Int): Cue = when {
        interruptionFilter !in setOf(0, 1) -> Cue.None
        ringerMode == 2 -> Cue.Tone
        ringerMode == 1 -> Cue.Vibrate
        else -> Cue.None
    }
}

/**
 * Process-wide wake front-end counters, readable through open access (`live` / `ear`). Counts and
 * timings only: never audio, transcripts or which words were said.
 */
internal object EarDiagnostics {
    private var source = ""
    private var captureStarts = 0L
    private var captureFailures = 0L
    private var windows = 0L
    private var speechWindows = 0L
    private var keywordWindows = 0L
    private var keywordHits = 0L
    private var keywordMisses = 0L
    private var keywordSlowDecodes = 0L
    private var droppedWindows = 0L
    private var recordOverruns = 0L
    private var queueHighWater = 0
    private var hits = 0L
    private var upgrades = 0L
    private var upgradeFailures = 0L
    private var attachFailures = 0L
    private var lastUpgradeMs: Long? = null
    private var lastFailure = ""
    private var lastHitAt = 0L
    private val failureCodes = linkedMapOf<String, Long>()

    @Synchronized fun captureStarted(from: String) { source = from; captureStarts++ }
    @Synchronized fun captureFailed(code: String) { captureFailures++; lastFailure = code; count(code) }
    @Synchronized fun window(speech: Boolean) { windows++; if (speech) speechWindows++ }
    @Synchronized fun keywordWindow() { keywordWindows++ }
    @Synchronized fun keywordMiss() { keywordMisses++ }
    @Synchronized fun keywordSlow() { keywordSlowDecodes++ }
    @Synchronized fun dropped(windows: Long, highWater: Int) { droppedWindows += windows; if (highWater > queueHighWater) queueHighWater = highWater }
    @Synchronized fun queueDepth(highWater: Int) { if (highWater > queueHighWater) queueHighWater = highWater }
    @Synchronized fun overrun() { recordOverruns++ }
    @Synchronized fun hit(from: String, keyword: Boolean, at: Long) { source = from; hits++; if (keyword) keywordHits++; lastHitAt = at }
    @Synchronized fun upgraded(ms: Long) { upgrades++; lastUpgradeMs = ms }
    @Synchronized fun upgradeFailed(code: String) { upgradeFailures++; lastFailure = code; count(code) }
    @Synchronized fun attachFailed() { attachFailures++ }

    private fun count(code: String) {
        failureCodes[code] = (failureCodes[code] ?: 0L) + 1
        while (failureCodes.size > 16) failureCodes.remove(failureCodes.keys.first())
    }

    @Synchronized fun toJson(): JSONObject = JSONObject()
        .put("source", source)
        .put("capture", JSONObject().put("starts", captureStarts).put("failures", captureFailures)
            .put("droppedWindows", droppedWindows).put("queueHighWater", queueHighWater).put("recordOverruns", recordOverruns))
        .put("vad", JSONObject().put("windows", windows).put("speechWindows", speechWindows))
        .put("keyword", JSONObject().put("windows", keywordWindows).put("hits", keywordHits).put("misses", keywordMisses)
            .put("slowDecodes", keywordSlowDecodes))
        .put("wake", JSONObject().put("hits", hits).put("upgrades", upgrades).put("upgradeFailures", upgradeFailures)
            .put("attachFailures", attachFailures).put("lastUpgradeMs", lastUpgradeMs ?: JSONObject.NULL)
            .put("lastHitAt", if (lastHitAt > 0) lastHitAt else JSONObject.NULL))
        .put("lastFailure", lastFailure.ifEmpty { JSONObject.NULL })
        .put("failureCodes", JSONObject().apply { failureCodes.forEach { (code, n) -> put(code, n) } })

    /** Host tests only. */
    @Synchronized fun clear() {
        source = ""; captureStarts = 0; captureFailures = 0; windows = 0; speechWindows = 0; keywordWindows = 0
        keywordHits = 0; keywordMisses = 0; keywordSlowDecodes = 0; droppedWindows = 0; recordOverruns = 0
        queueHighWater = 0; hits = 0; upgrades = 0; upgradeFailures = 0; attachFailures = 0; lastUpgradeMs = null
        lastFailure = ""; lastHitAt = 0; failureCodes.clear()
    }
}
