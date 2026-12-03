// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.SystemClock
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * One Live connect attempt, from `openConnection()` to ready or failure. Marks are monotonic
 * milliseconds written by the driver worker and by OkHttp's dispatcher thread; a stage that never
 * happened (or a pooled connection that skipped DNS/TCP/TLS) stays null, never 0. Holds no URL,
 * credential, header or speech.
 */
internal class ConnectTimingTracker(private val clock: () -> Long = { SystemClock.elapsedRealtime() }) {
    private val marks = ConcurrentHashMap<String, Long>()
    private val values = ConcurrentHashMap<String, Any>()

    /** Network events of the one HTTP call carrying this tracker as its request tag. */
    val listener: EventListener = object : EventListener() {
        override fun dnsStart(call: Call, domainName: String) = mark("dnsStart")
        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) = mark("dnsEnd")
        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) = mark("connectStart")
        override fun secureConnectStart(call: Call) = mark("secureConnectStart")
        override fun secureConnectEnd(call: Call, handshake: Handshake?) = mark("secureConnectEnd")
        override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) = mark("connectEnd")
        override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) {
            mark("connectFailed")
        }
        override fun requestHeadersStart(call: Call) = mark("requestHeadersStart")
        override fun responseHeadersEnd(call: Call, response: Response) = mark("responseHeadersEnd")
        override fun callFailed(call: Call, ioe: IOException) = mark("callFailed")
    }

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
        /**
         * One HTTP client per Audio Engine process: DNS cache, connection pool and TLS sessions survive
         * between Live connections. Each call's events go only to the tracker in its own request tag.
         */
        fun sharedClient(): OkHttpClient = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS).retryOnConnectionFailure(false)
            .eventListenerFactory(object : EventListener.Factory {
                override fun create(call: Call): EventListener =
                    call.request().tag(ConnectTimingTracker::class.java)?.listener ?: EventListener.NONE
            }).build()
    }
}
