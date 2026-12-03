// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members LiveTalk touches.
package org.agentos.audio
import android.content.Context
import android.os.ParcelFileDescriptor
import org.json.JSONObject
class AudioClient(context: Context, val listener: Listener) {
  interface Listener { fun connected(); fun event(event: String); fun failed(message: String); fun file(id: String, descriptor: ParcelFileDescriptor) }
  data class Call(val id: String, val method: String, val params: JSONObject)
  val calls = mutableListOf<Call>()
  init { latest = this }
  var connectCalls = 0
  fun connect() { connectCalls++ }
  fun promoteForeground(camera: Boolean = false) = promotionAllowed
  fun call(method: String, params: JSONObject): String {
    val id = "call-${calls.size}"
    calls.add(Call(id, method, params))
    return id
  }
  fun cancel(id: String) {}; fun close() {}
  companion object { lateinit var latest: AudioClient; var promotionAllowed = true }
}
