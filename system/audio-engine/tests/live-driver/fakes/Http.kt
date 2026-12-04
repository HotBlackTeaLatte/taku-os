// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members MossLiveDriver touches.
package okhttp3
import okio.ByteString
import java.util.concurrent.TimeUnit
open class WebSocket {
  val messages = mutableListOf<String>()
  val binary = mutableListOf<ByteArray>()
  fun send(value: String): Boolean { messages.add(value); return true }
  fun send(value: ByteString): Boolean { binary.add(value.toByteArray());return true }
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
class Request { class Builder { fun url(value: String) = this; fun header(name: String, value: String) = this; fun build() = Request() } }
class Response(val code: Int = 200, val body: Body? = null)
class Body { fun string() = "" }
class OkHttpClient {
  class Builder {
    fun connectTimeout(n: Long, unit: TimeUnit) = this
    fun readTimeout(n: Long, unit: TimeUnit) = this
    fun pingInterval(n: Long, unit: TimeUnit) = this
    fun retryOnConnectionFailure(value: Boolean) = this
    fun build() = OkHttpClient()
  }
  val dispatcher = Dispatcher()
  val connectionPool = Pool()
  fun newWebSocket(request: Request, listener: WebSocketListener) = WebSocket()
}
class Dispatcher { val executorService = Executor() }
class Executor { fun shutdown() {} }
class Pool { fun evictAll() {} }
