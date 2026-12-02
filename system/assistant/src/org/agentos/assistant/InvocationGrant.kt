package org.agentos.assistant

import org.json.JSONObject

/**
 * The automatic one-shot screenshot of a power-key invocation, as the gateway tracks it.
 *
 * Only a `composer/submit` that names the invocation (the overlay it opened, by `invocationId`)
 * can claim it, so it never reaches another conversation or surface. The claim is held by that
 * request until its delivery settles: it returns to the invocation if the message was not sent,
 * so a retry carries the screenshot, and it is spent once the runtime accepts or queues it.
 */
internal data class InvocationGrant(val available: Boolean, val claimedBy: String? = null) {
    /** Unclaimed: the next submit naming the invocation would attach its screenshot. */
    val pending: Boolean get() = available && claimedBy == null

    /** The grant held by [requestId], or null when it is spent or held by another request. */
    fun claim(requestId: String): InvocationGrant? =
        if (available && (claimedBy == null || claimedBy == requestId)) copy(claimedBy = requestId) else null

    /** [requestId] will not be sent: the next submit naming the invocation may claim the grant. */
    fun release(requestId: String): InvocationGrant = if (claimedBy == requestId) copy(claimedBy = null) else this

    /** The outcome of [requestId]'s delivery: `notSent` returns the grant, `accepted`/`queued` spend it. */
    fun settle(requestId: String, state: String): InvocationGrant = when {
        claimedBy != requestId -> this
        state == "notSent" -> copy(claimedBy = null)
        state == "accepted" || state == "queued" -> NONE
        else -> this // Delivery unknown: a retry reuses the same request and its frozen screenshot.
    }

    companion object {
        @JvmField val NONE = InvocationGrant(false)
        private val BEGIN_FIELDS = setOf("operation", "capturedAt", "autoScreenshot", "invocationId")

        /**
         * `assistInvocation` `begin`: `{operation, capturedAt, autoScreenshot?, invocationId?}`, where
         * `autoScreenshot` is a boolean and `invocationId` a UUID.
         */
        @JvmStatic
        fun validBegin(input: JSONObject): Boolean {
            if (!input.keys().asSequence().all(BEGIN_FIELDS::contains) || input.opt("capturedAt") !is Number) return false
            if (input.has("autoScreenshot") && input.opt("autoScreenshot") !is Boolean) return false
            val id = input.opt("invocationId") ?: return true
            return id is String && AgentGatewayProtocol.isUuid(id)
        }
    }
}
