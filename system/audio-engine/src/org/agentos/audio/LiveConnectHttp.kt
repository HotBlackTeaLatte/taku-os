// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.SystemClock
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * The engine's shared HTTP client for Live connections, with connect timing hooks that also work for
 * WebSockets. OkHttp's `RealWebSocket.connect` replaces the client's `EventListener` with `NONE` and
 * skips network interceptors, so timing is taken where a WebSocket call does go: an application
 * interceptor binds the request's [ConnectTimingTracker] tag to the call thread; DNS, the TCP connect
 * and the TLS handshake of that call mark it through wrapping [Dns], [SocketFactory] and
 * [SSLSocketFactory]. A pooled connection has no DNS, TCP or TLS marks, so those stages stay null.
 */
internal object LiveConnectHttp {
    private val current = ThreadLocal<ConnectTimingTracker?>()

    /** Marks [name] on the tracker of the call running on this thread, if any. */
    private fun mark(name: String) { current.get()?.mark(name) }

    private val timedDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            mark("dnsStart")
            try { return Dns.SYSTEM.lookup(hostname) } finally { mark("dnsEnd") }
        }
    }

    private class TimedSocket : Socket() {
        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            mark("connectStart")
            try { super.connect(endpoint, timeout) } catch (failure: Exception) { mark("connectFailed"); throw failure }
            mark("connectEnd")
        }
    }

    private val timedSockets = object : SocketFactory() {
        private val plain = getDefault()
        override fun createSocket(): Socket = TimedSocket()
        override fun createSocket(host: String?, port: Int) = plain.createSocket(host, port)
        override fun createSocket(host: String?, port: Int, local: InetAddress?, localPort: Int) = plain.createSocket(host, port, local, localPort)
        override fun createSocket(host: InetAddress?, port: Int) = plain.createSocket(host, port)
        override fun createSocket(address: InetAddress?, port: Int, local: InetAddress?, localPort: Int) = plain.createSocket(address, port, local, localPort)
    }

    /**
     * The TLS handshake end, observed on the socket OkHttp wraps; the tracker is captured on the call
     * thread because the listener may run elsewhere.
     */
    private class TimedTls(private val tls: SSLSocketFactory) : SSLSocketFactory() {
        private fun watch(socket: Socket): Socket {
            val tracker = current.get()
            if (tracker != null && socket is SSLSocket) {
                tracker.at("connectEnd")?.let { tracker.mark("secureConnectStart", it) }
                socket.addHandshakeCompletedListener { tracker.mark("secureConnectEnd") }
            }
            return socket
        }
        override fun getDefaultCipherSuites(): Array<String> = tls.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = tls.supportedCipherSuites
        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean) = watch(tls.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String?, port: Int) = watch(tls.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, local: InetAddress?, localPort: Int) = watch(tls.createSocket(host, port, local, localPort))
        override fun createSocket(host: InetAddress?, port: Int) = watch(tls.createSocket(host, port))
        override fun createSocket(address: InetAddress?, port: Int, local: InetAddress?, localPort: Int) = watch(tls.createSocket(address, port, local, localPort))
    }

    private val trust: X509TrustManager by lazy {
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as java.security.KeyStore?) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
    }
    private val timedTls: SSLSocketFactory by lazy { TimedTls(SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory) }

    /**
     * First in the chain, on the call thread: binds the tracker for DNS, connect and TLS, then times
     * the upgrade from the moment the connection was ready (TLS end, else TCP end, else the call start
     * for a pooled connection) to the 101 response.
     */
    private val bind = Interceptor { chain ->
        val tracker = chain.request().tag(ConnectTimingTracker::class.java)
        val previous = current.get()
        current.set(tracker)
        val start = SystemClock.elapsedRealtime()
        try {
            val response = chain.proceed(chain.request())
            tracker?.let { t ->
                t.mark("requestHeadersStart", t.at("secureConnectEnd") ?: t.at("connectEnd") ?: start)
                t.mark("responseHeadersEnd")
            }
            response
        } catch (failure: Exception) { tracker?.mark("callFailed"); throw failure }
        finally { current.set(previous) }
    }

    /** One client per engine process: DNS cache, connection pool and TLS sessions survive between Live connections. */
    fun sharedClient(): OkHttpClient = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS).retryOnConnectionFailure(false)
        .dns(timedDns).socketFactory(timedSockets).sslSocketFactory(timedTls, trust)
        .addInterceptor(bind).build()
}
