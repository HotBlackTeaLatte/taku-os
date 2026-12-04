// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members MossLiveDriver and ConnectTimingTracker touch.
package okhttp3
import okio.ByteString
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
open class WebSocket {
  val messages = mutableListOf<String>()
  val binary = mutableListOf<ByteArray>()
  /** A dead socket refuses sends (OkHttp returns false), as in production. */
  var acceptSends = true
  fun send(value: String): Boolean { if(!acceptSends) return false; messages.add(value); return true }
  fun send(value: ByteString): Boolean { if(!acceptSends) return false; binary.add(value.toByteArray()); return true }
  fun queueSize() = 0L
  fun close(code: Int, message: String?) = true
  fun cancel() {}
}
open class WebSocketListener {
  open fun onOpen(ws: WebSocket, response: Response) {}
  open fun onMessage(ws: WebSocket, text: String) {}
  open fun onMessage(ws: WebSocket, bytes: ByteString) {}
  open fun onFailure(ws: WebSocket, error: Throwable, response: Response?) {}
  open fun onClosing(ws: WebSocket, code: Int, reason: String) {}
}
class Request(private val tags: Map<Class<*>, Any> = emptyMap()) {
  @Suppress("UNCHECKED_CAST") fun <T> tag(type: Class<out T>): T? = tags[type] as T?
  class Builder {
    private val tags = mutableMapOf<Class<*>, Any>()
    fun url(value: String) = this; fun header(name: String, value: String) = this
    fun <T> tag(type: Class<in T>, value: T?) = apply { if(value != null) tags[type] = value as Any }
    fun build() = Request(tags.toMap())
  }
}
class Response(val code: Int = 200, val body: Body? = null)
class Body { fun string() = "" }
class Call(private val request: Request) { fun request() = request }
class Handshake
enum class Protocol { HTTP_1_1 }
open class EventListener {
  interface Factory { fun create(call: Call): EventListener }
  open fun dnsStart(call: Call, domainName: String) {}
  open fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {}
  open fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {}
  open fun secureConnectStart(call: Call) {}
  open fun secureConnectEnd(call: Call, handshake: Handshake?) {}
  open fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {}
  open fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) {}
  open fun requestHeadersStart(call: Call) {}
  open fun responseHeadersEnd(call: Call, response: Response) {}
  open fun callFailed(call: Call, ioe: IOException) {}
  companion object { val NONE = EventListener() }
}
class OkHttpClient(val eventListenerFactory: EventListener.Factory? = null) {
  class Builder {
    private var factory: EventListener.Factory? = null
    fun connectTimeout(n: Long, unit: TimeUnit) = this
    fun readTimeout(n: Long, unit: TimeUnit) = this
    fun pingInterval(n: Long, unit: TimeUnit) = this
    fun retryOnConnectionFailure(value: Boolean) = this
    fun eventListenerFactory(value: EventListener.Factory) = apply { factory = value }
    fun build() = OkHttpClient(factory)
  }
  val dispatcher = Dispatcher()
  val connectionPool = Pool()
  val requests = mutableListOf<Request>()
  fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket { requests.add(request); return WebSocket() }
}
class Dispatcher { val executorService = Executor() }
class Executor { var shutdown = false; fun shutdown() { shutdown = true } }
class Pool { var evicted = false; fun evictAll() { evicted = true } }

