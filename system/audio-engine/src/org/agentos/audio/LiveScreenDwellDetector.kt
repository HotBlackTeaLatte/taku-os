// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Notices when the shared screen (never the camera) stops changing. It reads only the encoder's
 * frame sizes: periodic key frames are ignored, one large delta frame (a tap into a detail page or
 * an app switch) or consecutive medium delta frames (scrolling) count as visual motion and restart a
 * [dwellMs] countdown on its own timer ([schedule]; the encoder repeats a still frame only every
 * three seconds, so frames cannot be the clock). When the countdown expires it takes exactly one
 * coarse 64-bit difference hash of the screen ([fingerprint]) and reports the screen settled only
 * if it differs enough from the last reported one. No pixels leave this class.
 */
internal class LiveScreenDwellDetector(
    private val clock: () -> Long,
    /** Runs [action] after [delayMs] off the caller's thread; returns a cancel handle. */
    private val schedule: (delayMs: Long, action: () -> Unit) -> (() -> Unit),
    /** One-shot screen hash, or null when the system build cannot mirror the screen. */
    private val fingerprint: () -> Long?,
    /** A reason to stay quiet right now (other media playing), checked when the countdown expires. */
    private val suppressed: () -> String?,
    private val listener: Listener,
) {
    interface Listener {
        fun motion(seq: Long)
        fun settled(seq: Long, visualHash: String, dwellMs: Int)
        fun skipped(seq: Long, reason: String)
    }

    private var seq = 0L
    private var dwellMs = 3000
    private var cancel: (() -> Unit)? = null
    private var mediumSince = 0L
    private var mediumCount = 0
    private var lastHash: Long? = null
    private var active = false

    /** Screen sharing started (or resumed): the first page is evaluated once it settles. */
    @Synchronized fun start(dwell: Int) {
        active = true
        dwellMs = dwell
        mediumCount = 0
        motion()
    }

    /** Sharing stopped, masked or paused: nothing is pending and nothing is reported. */
    @Synchronized fun stop() {
        active = false
        cancel?.invoke(); cancel = null
        mediumCount = 0
    }

    @Synchronized fun frame(keyFrame: Boolean, size: Int) {
        if (!active || keyFrame) return
        val now = clock()
        when {
            size >= LARGE_DELTA_BYTES -> motion()
            size >= MEDIUM_DELTA_BYTES -> {
                if (mediumCount == 0 || now - mediumSince > MEDIUM_WINDOW_MS) { mediumSince = now; mediumCount = 0 }
                if (++mediumCount >= MEDIUM_FRAMES) { mediumCount = 0; motion() }
            }
            else -> Unit
        }
    }

    private fun motion() {
        val current = ++seq
        cancel?.invoke()
        listener.motion(current)
        cancel = schedule(dwellMs.toLong()) { expire(current) }
    }

    private fun expire(expected: Long) {
        val (current, dwell) = synchronized(this) {
            if (!active || expected != seq) return
            cancel = null
            seq to dwellMs
        }
        suppressed()?.let { listener.skipped(current, it); return }
        // The hash runs outside the lock: it blocks on a one-shot mirror for at most a few hundred ms.
        val hash = fingerprint() ?: run { listener.skipped(current, "NO_CAPTURE_VIDEO_OUTPUT"); return }
        synchronized(this) {
            if (!active || current != seq) return
            val previous = lastHash
            if (previous != null && java.lang.Long.bitCount(previous xor hash) < MIN_HAMMING) {
                listener.skipped(current, "SAME_SCREEN"); return
            }
            lastHash = hash
        }
        listener.settled(current, java.lang.Long.toHexString(hash), dwell)
    }

    companion object {
        /** A delta frame this large is a page change (2 fps, 400 kbps screen stream). */
        const val LARGE_DELTA_BYTES = 12_000
        /** Delta frames this large, [MEDIUM_FRAMES] within [MEDIUM_WINDOW_MS], are scrolling. */
        const val MEDIUM_DELTA_BYTES = 3_000
        const val MEDIUM_FRAMES = 2
        const val MEDIUM_WINDOW_MS = 1_500L
        /** Bits of the 64-bit difference hash that must differ from the last evaluated screen. */
        const val MIN_HAMMING = 10

        /**
         * 64-bit difference hash of a 9x8 luminance grid (row-major): each bit says whether a cell is
         * brighter than its right neighbour.
         */
        fun dHash(luma: IntArray): Long {
            require(luma.size == 72)
            var hash = 0L
            for (y in 0 until 8) for (x in 0 until 8) {
                hash = hash shl 1
                if (luma[y * 9 + x] > luma[y * 9 + x + 1]) hash = hash or 1L
            }
            return hash
        }
    }
}
