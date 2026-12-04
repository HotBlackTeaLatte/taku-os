// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

/**
 * One Live connect attempt, from `openConnection()` to ready or failure. Marks are monotonic
 * milliseconds written by the driver worker and by OkHttp's call thread ([LiveConnectHttp]); a stage that never
 * happened (or a pooled connection that skipped DNS/TCP/TLS) stays null, never 0. Holds no URL,
 * credential, header or speech.
 */
internal class ConnectTimingTracker(private val clock: () -> Long = { SystemClock.elapsedRealtime() }) {
    private val marks = ConcurrentHashMap<String, Long>()
    private val values = ConcurrentHashMap<String, Any>()

    /**
     * A fresh tracker for the replacement connection after a rejected resume: network stages restart
     * so the two calls never mix, while the overall start and audio setup carry over.
     */
    fun retry(): ConnectTimingTracker = ConnectTimingTracker(clock).also { next ->
        marks["start"]?.let { next.marks["start"] = it }
        for(key in AUDIO_KEYS) values[key]?.let { next.values[key] = it }
        next.values["attempts"] = ((values["attempts"] as? Int) ?: 1) + 1
        next.values["resumeRejected"] = true
    }

    /** First occurrence wins: a retried stage keeps its original start. */
    fun mark(name: String, at: Long = clock()) { marks.putIfAbsent(name, at) }
    fun remark(name: String, at: Long = clock()) { marks[name] = at }
    fun has(name: String) = marks.containsKey(name)
    fun at(name: String): Long? = marks[name]
    fun put(name: String, value: Any) { values[name] = value }
    fun value(name: String): Any? = values[name]

    private fun span(from: String, vararg to: String): Long? {
        val start = marks[from] ?: return null
        val end = to.firstNotNullOfOrNull { marks[it] } ?: return null
        return (end - start).coerceAtLeast(0L)
    }

    /** The breakdown as a flat map (stable keys, explicit nulls) for status, events and the log. */
    fun snapshot(): Map<String, Any?> {
        val failedAt = arrayOf("callFailed", "connectFailed", "failed")
        val reused = has("requestHeadersStart") && !has("connectStart")
        return linkedMapOf(
            "ok" to (values["ok"] ?: false),
            "failure" to values["failure"],
            "attempts" to (values["attempts"] ?: 1),
            "resumeRejected" to (values["resumeRejected"] ?: false),
            "connectionReused" to reused,
            "credentialMs" to span("credentialStart", "credentialEnd", *failedAt),
            "dnsMs" to span("dnsStart", "dnsEnd", *failedAt),
            "tcpMs" to span("connectStart", "secureConnectStart", "connectEnd", *failedAt),
            "tlsMs" to span("secureConnectStart", "secureConnectEnd", *failedAt),
            "wsUpgradeMs" to span("requestHeadersStart", "responseHeadersEnd", *failedAt),
            "attachRttMs" to span("attachSent", "attached", *failedAt),
            "configureRttMs" to span("configureSent", "configured", *failedAt),
            "updateRttMs" to span("updateSent", "updated", *failedAt),
            "audioIoStartMs" to values["audioIoStartMs"],
            "routeMs" to values["routeMs"],
            "recordAecMs" to values["recordAecMs"],
            "trackMs" to values["trackMs"],
            "audioParallel" to (values["audioParallel"] ?: false),
            "audioWaitMs" to values["audioWaitMs"],
            "videoStartMs" to span("videoStart", "videoFirstKey"),
            "totalEngineMs" to span("start", "ready", *failedAt),
        ).apply { this@ConnectTimingTracker.values["update"]?.let { put("update", it) } }
    }

    fun line(): String = snapshot().entries.joinToString(" ") { (key, value) -> "$key=${value ?: "null"}" }

    companion object {
        private val AUDIO_KEYS = listOf("audioIoStartMs", "routeMs", "recordAecMs", "trackMs", "audioParallel", "audioPrepareMs")
    }
}
