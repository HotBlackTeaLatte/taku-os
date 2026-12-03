// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members LiveTalk touches.
package org.agentos.agent.home.assistant
import android.content.Context
import android.os.ParcelFileDescriptor
import org.json.JSONObject
internal data class LiveInput(val itemId: String, val text: String)
internal data class LiveRequest(val sessionId: String, val threadId: String, val callId: String, val version: Long, val inputs: List<LiveInput>, val requestId: String = "test-request") {
  val text = inputs.joinToString("\n", transform = LiveInput::text)
}
internal data class LiveReceipt(val state: String, val taskId: String? = null, val code: String? = null) {
  val pending get() = state == "deliveryUnknown"
  val accepted get() = state == "accepted" || state == "queued"
}
internal class LiveTalkDelivery {
  val submitted = mutableListOf<LiveRequest>()
  val steered = mutableListOf<Triple<String, String, String>>()
  val answered = mutableListOf<Pair<String, JSONObject>>()
  var onSubmit: (LiveRequest) -> LiveReceipt = { LiveReceipt("notSent") }
  var onTask: suspend (String, LiveRequest, String) -> JSONObject = { _, _, _ -> JSONObject() }
  var onSteer: suspend (String, String, String) -> JSONObject = { _, _, _ -> JSONObject().put("state", "accepted") }
  var onPendingRequest: (String, String?) -> JSONObject? = { _, _ -> null }
  suspend fun reconcileArchived(thread: String, session: String): LiveRequest? = null
  suspend fun reconcile(request: LiveRequest) = LiveReceipt("notSent")
  suspend fun task(method: String, request: LiveRequest, taskId: String, allowed: () -> Boolean = { true }): JSONObject {
    if (!allowed()) throw GatewayException("INPUT_REVOKED", "request revoked before dispatch")
    return onTask(method, request, taskId)
  }
  var onProactive: suspend (String, Long, List<String>) -> JSONObject = { _, _, _ -> JSONObject().put("speak", false).put("reason", "MODEL_DECLINED") }
  val proactiveCalls = mutableListOf<Triple<String, Long, List<String>>>()
  var styleWrites = mutableListOf<String>(); var styleFailure: String? = null
  suspend fun proactiveEvaluate(sessionId: String, style: String, seq: Long, recentTopics: List<String>, screenshot: ParcelFileDescriptor): JSONObject {
    screenshot.close(); proactiveCalls.add(Triple(style, seq, recentTopics)); return onProactive(style, seq, recentTopics)
  }
  fun configureProactiveStyle(style: String) { styleFailure?.let { throw GatewayException(it, "refused") }; styleWrites.add(style) }
  private var threadCount = 0
  suspend fun createThread() = "thread-${++threadCount}"
  suspend fun submit(request: LiveRequest, allowed: () -> Boolean, screenshot: ParcelFileDescriptor?): LiveReceipt {
    if (!allowed()) return LiveReceipt("notSent", code = "INPUT_REVOKED")
    submitted.add(request)
    return onSubmit(request)
  }
  suspend fun steer(thread: String, turn: String, text: String, allowed: () -> Boolean): JSONObject {
    if (!allowed()) throw GatewayException("INPUT_REVOKED", "request revoked before dispatch")
    steered.add(Triple(thread, turn, text))
    return onSteer(thread, turn, text)
  }
  suspend fun pendingRequest(thread: String, turn: String?): JSONObject? = onPendingRequest(thread, turn)
  suspend fun answer(thread: String, key: String, response: JSONObject, allowed: () -> Boolean) {
    if (!allowed()) throw GatewayException("INPUT_REVOKED", "request revoked before dispatch")
    answered.add(key to response)
  }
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
