// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members LiveTalk touches.
package org.agentos.agent.home.assistant
import android.content.Context
import android.os.ParcelFileDescriptor
import org.json.JSONObject
internal data class LiveInput(val itemId: String, val text: String)
internal data class LiveRequest(val sessionId: String, val threadId: String, val callId: String, val version: Long, val inputs: List<LiveInput>, val requestId: String = "test-request")
internal data class LiveReceipt(val state: String, val taskId: String? = null, val code: String? = null) {
  val pending get() = state == "deliveryUnknown"
  val accepted get() = state == "accepted" || state == "queued"
}
internal class LiveTalkDelivery {
  suspend fun reconcileArchived(thread: String, session: String): LiveRequest? = null
  suspend fun reconcile(request: LiveRequest) = LiveReceipt("notSent")
  suspend fun task(method: String, request: LiveRequest, taskId: String, allowed: () -> Boolean = { true }) = JSONObject()
  suspend fun createThread() = "thread"
  suspend fun submit(request: LiveRequest, allowed: () -> Boolean, screenshot: ParcelFileDescriptor?) = LiveReceipt("notSent")
  suspend fun steer(thread: String, turn: String, text: String, allowed: () -> Boolean) = JSONObject()
  suspend fun pendingRequest(thread: String, turn: String?): JSONObject? = null
  suspend fun answer(thread: String, key: String, response: JSONObject, allowed: () -> Boolean) {}
}
internal class AssistantException(val code: String, message: String): RuntimeException(message)
internal class GatewayException(val code: String, message: String): RuntimeException(message)
internal object AssistantSession { const val MAX_TEXT = 16_000 }
internal object VoiceState { const val LEVEL_HISTORY = 32 }
internal object LiveTalkSetup {
  fun service(code: String, provider: String?, settings: JSONObject?): String? = null
  fun missingKey(code: String) = false
  fun readAudioSettings(context: Context) = JSONObject()
}
