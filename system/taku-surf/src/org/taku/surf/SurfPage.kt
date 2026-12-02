package org.taku.surf

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.JavaScriptExecutionException
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewOutcomeReceiver
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale
import java.util.UUID

internal fun surfOrigin(url: String): String? {
    val uri = try { URI(url) } catch (_: Exception) { return null }
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
    if (scheme != "http" && scheme != "https") return null
    val host = uri.host?.lowercase(Locale.ROOT) ?: return null
    if (uri.rawUserInfo != null || uri.port == 0 || uri.port !in -1..65535) return null
    val defaultPort = if (scheme == "https") 443 else 80
    val port = if (uri.port == -1 || uri.port == defaultPort) "" else ":${uri.port}"
    return "$scheme://$host$port"
}

internal class SurfPage(private val view: WebView) {
    private class Document(val id: String, val origin: String) {
        var endpoint: Endpoint? = null
    }

    private data class Endpoint(val origin: String, val proof: String, val proxy: JavaScriptReplyProxy)
    private data class Registration(
        val identifier: String,
        val origin: String,
        val source: String,
        val allocationId: String?,
        val handle: ScriptHandler,
    )

    private class Pending(
        val request: String,
        val document: Document,
        val allocationId: String?,
        val guard: () -> Unit,
        val callback: (Result<JSONObject>) -> Unit,
        val metadata: Boolean,
    ) {
        lateinit var timeout: Runnable
        var timedOut = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val bridge = "takuSurf" + UUID.randomUUID().toString().replace("-", "")
    private val marker = "data-" + bridge.lowercase(Locale.ROOT)
    private val worlds = evaluationSupported()
    private val endpoints = LinkedHashMap<String, Endpoint>()
    private val scripts = LinkedHashMap<String, Registration>()
    private val bootstrap: ScriptHandler?
    private var document: Document? = null
    private var pending: Pending? = null
    private var destroyed = false

    init {
        // Origin and frame provenance come from WebView, not from the message body.
        val listener = WebViewCompat.WebMessageListener { _, message, source, mainFrame, proxy ->
            if (!destroyed && mainFrame && message.type == WebMessageCompat.TYPE_STRING) {
                surfOrigin(source.toString())?.let { origin -> receive(message.data, origin, proxy) }
            }
        }
        val source = surfDocumentBootstrap(bridge, marker)
        bootstrap = if (worlds) {
            val world = WebViewCompat.getExecutionWorld(view, bridge)
            WebViewCompat.addWebMessageListener(view, bridge, ORIGIN_RULES, world, listener)
            WebViewCompat.addJavaScriptOnEvent(
                view, source, WebViewCompat.INJECTION_EVENT_DOCUMENT_START, ORIGIN_RULES, world,
            )
        } else if (metadataSupported()) {
            WebViewCompat.addWebMessageListener(view, bridge, ORIGIN_RULES, listener)
            WebViewCompat.addDocumentStartJavaScript(view, source, ORIGIN_RULES)
        } else null
    }

    fun onPageStarted() {
        document = null
        endpoints.clear()
        pending?.let { complete(it, Result.failure(stale())) }
    }

    fun onPageCommitVisible(url: String, documentId: String) {
        if (destroyed) return
        document = surfOrigin(url)?.let { Document(documentId, it) }
        pending?.let { complete(it, Result.failure(stale())) }
        val newDocument = document ?: return
        if (bootstrap == null) return
        // Only an endpoint independently observed before this commit can bind to the new ID.
        // This fixed WebView read correlates it to the visible document.
        val candidates = endpoints.toMap()
        endpoints.clear()
        if (candidates.isEmpty()) return
        val readMarker = "[location.href, document.documentElement?.getAttribute(${JSONObject.quote(marker)})]"
        view.evaluateJavascript(readMarker) { value ->
            if (document === newDocument) {
                val identity = runCatching { JSONArray(value ?: "null") }.getOrNull()
                val liveUrl = identity?.opt(0) as? String
                val endpoint = (identity?.opt(1) as? String)?.let(candidates::get)
                if (endpoint?.origin == newDocument.origin && httpSurfUrl(liveUrl) == url) {
                    newDocument.endpoint = endpoint
                }
            }
        }
    }

    fun destroy() {
        destroyed = true
        document = null
        pending?.let { complete(it, Result.failure(SurfError("TARGET_GONE", "Page target is gone"))) }
        endpoints.clear()
        scripts.clear()
        // The owner destroys the WebView immediately, including its listeners and handles.
    }

    fun revoke(allocationId: String) {
        val revoked = scripts.values.filter { it.allocationId == allocationId }
        revoked.forEach {
            it.handle.remove()
            scripts.remove(it.identifier)
        }
        pending?.takeIf { it.allocationId == allocationId }?.let {
            complete(it, Result.failure(SurfError("SCREEN_AGENT_PAUSED", "Agent page access was revoked")))
        }
    }

    fun scripts(): JSONObject = JSONObject().put("scripts", JSONArray().apply {
        scripts.values.forEach {
            put(JSONObject().put("identifier", it.identifier).put("origin", it.origin).put("source", it.source))
        }
    })

    fun send(
        method: String,
        documentId: String?,
        params: JSONObject,
        allocationId: String?,
        guard: () -> Unit,
        callback: (Result<JSONObject>) -> Unit,
    ) {
        if (method == "Runtime.evaluate") {
            val input = runCatching {
                val expression = textParam(params, "expression", 2)
                if (params.opt("returnByValue") != true) invalid("returnByValue must be true")
                val selected = currentDocument(documentId)
                if (!worlds) unavailable("Document-bound JavaScript evaluation")
                selected to expression
            }.getOrElse { callback(Result.failure(it)); return }
            request(input.first, allocationId, guard, callback, input.second)
            return
        }
        callback(runCatching {
            guard()
            when (method) {
                "Page.addScriptToEvaluateOnNewDocument" -> {
                    val source = textParam(params, "source", 1)
                    val selected = currentDocument(documentId)
                    if (!documentStartSupported()) unavailable("Document-start scripts")
                    if (scripts.size >= 8) throw SurfError("RESULT_TOO_LARGE", "This target already has eight scripts")
                    val id = UUID.randomUUID().toString()
                    val handle = WebViewCompat.addDocumentStartJavaScript(
                        view, "if (window === window.top) {\n$source\n}", setOf(selected.origin),
                    )
                    scripts[id] = Registration(id, selected.origin, source, allocationId, handle)
                    JSONObject().put("identifier", id)
                }
                "Page.removeScriptToEvaluateOnNewDocument" -> {
                    if (params.length() != 1) invalid("Only identifier is supported")
                    val id = (params.opt("identifier") as? String)?.takeIf { it.isNotEmpty() }
                        ?: invalid("identifier must be a non-empty string")
                    val registration = scripts[id]?.takeIf { allocationId == null || it.allocationId == allocationId }
                        ?: invalid("Unknown script identifier")
                    registration.handle.remove()
                    scripts.remove(id)
                    JSONObject()
                }
                else -> throw SurfError("UNKNOWN_METHOD", "Unsupported CDP method")
            }
        })
    }

    fun inspect(
        documentId: String,
        allocationId: String?,
        guard: () -> Unit,
        callback: (Result<JSONObject>) -> Unit,
    ) {
        val selected = runCatching {
            guard()
            currentDocument(documentId)
        }.getOrElse { callback(Result.failure(it)); return }
        if (selected.origin.startsWith("http://")) {
            callback(Result.success(JSONObject().put("manifestReason", "HTTPS_REQUIRED")))
            return
        }
        if (bootstrap == null) {
            callback(Result.failure(SurfError("NO_WEBVIEW_FEATURE", "Page manifest inspection is unavailable on this WebView")))
            return
        }
        request(selected, allocationId, guard, callback, null)
    }

    private fun request(
        selected: Document,
        allocationId: String?,
        guard: () -> Unit,
        callback: (Result<JSONObject>) -> Unit,
        expression: String?,
    ) {
        val preparation = runCatching {
            guard()
            if (pending != null) throw SurfError("TARGET_BUSY", "A page request is already running")
            selected.endpoint ?: throw SurfError("DOCUMENT_NOT_READY", "Document context has not connected")
        }
        val endpoint = preparation.getOrElse { callback(Result.failure(it)); return }
        val call = Pending(UUID.randomUUID().toString(), selected, allocationId, guard, callback, expression == null)
        call.timeout = Runnable {
            val timeout = Result.failure<JSONObject>(SurfError("TIMEOUT", "The page did not complete the request"))
            if (call.metadata) {
                complete(call, timeout)
            } else if (pending === call) {
                // The renderer may still be executing the expression. Keep its slot until it replies.
                call.timedOut = true
                deliver(call, timeout)
            }
        }
        pending = call
        main.postDelayed(call.timeout, if (call.metadata) METADATA_TIMEOUT_MS else EVALUATION_TIMEOUT_MS)
        try {
            if (expression == null) {
                endpoint.proxy.postMessage(JSONObject().put("inspect", call.request).put("token", endpoint.proof).toString())
            } else {
                val source = surfEvaluationScript(marker, endpoint.proof, expression)
                endpoint.proxy.executeJavaScript(source, object : WebViewOutcomeReceiver<String, JavaScriptExecutionException> {
                    override fun onResult(result: String) {
                        if (pending !== call) return
                        if (call.timedOut) release(call)
                        else complete(call, runCatching { parseEvaluation(result) })
                    }

                    override fun onError(error: JavaScriptExecutionException) {
                        val failure = if (error.errorType == JavaScriptExecutionException.ERROR_FRAME_DESTROYED) stale()
                            else SurfError("UNSUPPORTED_RESULT", "The document could not evaluate the expression")
                        complete(call, Result.failure(failure))
                    }
                })
            }
        } catch (_: UnsupportedOperationException) {
            complete(call, Result.failure(SurfError("NO_WEBVIEW_FEATURE", "WebView does not support this page operation")))
        } catch (_: IllegalStateException) {
            complete(call, Result.failure(stale()))
        }
    }

    private fun parseEvaluation(raw: String): JSONObject {
        if (raw.toByteArray(Charsets.UTF_8).size > SCRIPT_LIMIT) {
            throw SurfError("RESULT_TOO_LARGE", "Evaluation result exceeds 32 KiB")
        }
        val value = (runCatching { JSONObject(raw) }.getOrNull())
            ?: throw SurfError("UNSUPPORTED_RESULT", "The expression did not return a supported result")
        return when (value.optString("status")) {
            "ok" -> value.getJSONObject("response")
            "exception" -> JSONObject().put("result", JSONObject().put("type", "undefined"))
                .put("exceptionDetails", JSONObject().put("exceptionId", 1)
                    .put("text", "Uncaught").put("lineNumber", 0).put("columnNumber", 0)
                    .put("exception", JSONObject().put("type", "string").put("value", value.getString("message"))))
            "stale" -> throw stale()
            "large" -> throw SurfError("RESULT_TOO_LARGE", "Evaluation result exceeds 32 KiB")
            else -> throw SurfError("UNSUPPORTED_RESULT", "Expected undefined or a synchronous JSON value")
        }
    }

    private fun receive(data: String?, origin: String, proxy: JavaScriptReplyProxy) {
        if (data == null || data.length > MAX_METADATA_MESSAGE) return
        if (data.startsWith("ready:") && data.length == 71) {
            val marker = data.substring(6, 38)
            val proof = data.substring(39)
            if (data[38] != ':' || !TOKEN.matches(marker) || !TOKEN.matches(proof)) return
            if (document == null && endpoints.size < 4) endpoints.putIfAbsent(marker, Endpoint(origin, proof, proxy))
            return
        }
        val request = pending ?: return
        val endpoint = request.document.endpoint ?: return
        if (!request.metadata || endpoint.proxy !== proxy || endpoint.origin != origin) return
        val response = runCatching { JSONObject(data) }.getOrNull() ?: return
        if (response.optString("request") != request.request || response.optString("token") != endpoint.proof) return
        complete(request, Result.success(response))
    }

    private fun complete(call: Pending, answer: Result<JSONObject>) {
        if (release(call) && !call.timedOut) deliver(call, answer)
    }

    private fun release(call: Pending): Boolean {
        if (pending !== call) return false
        pending = null
        main.removeCallbacks(call.timeout)
        return true
    }

    private fun deliver(call: Pending, answer: Result<JSONObject>) {
        call.callback(runCatching {
            call.guard()
            val result = answer.getOrThrow()
            if (document !== call.document) throw stale()
            result
        })
    }

    private fun currentDocument(id: String?): Document {
        if (id.isNullOrEmpty()) invalid("documentId is required")
        val selected = document ?: throw SurfError("DOCUMENT_NOT_READY", "No document has committed")
        if (id != selected.id) throw stale()
        return selected
    }

    private fun textParam(params: JSONObject, name: String, count: Int): String {
        if (params.length() != count) invalid("Unsupported CDP parameters")
        val text = (params.opt(name) as? String)?.takeIf { it.isNotEmpty() }
            ?: invalid("$name must be a non-empty string")
        if (text.toByteArray(Charsets.UTF_8).size > SCRIPT_LIMIT) invalid("$name exceeds 32 KiB")
        return text
    }

    companion object {
        private const val SCRIPT_LIMIT = 32 * 1024
        private const val MAX_METADATA_MESSAGE = 780 * 1024
        private const val EVALUATION_TIMEOUT_MS = 3_000L
        private const val METADATA_TIMEOUT_MS = 7_000L
        private val TOKEN = Regex("[0-9a-f]{32}")
        private val ORIGIN_RULES = setOf("*")

        fun evaluationSupported(): Boolean =
            WebViewFeature.isFeatureSupported(WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD)

        fun documentStartSupported(): Boolean =
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)

        fun metadataSupported(): Boolean = evaluationSupported() || (documentStartSupported() &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER))

        private fun invalid(message: String): Nothing = throw SurfError("INVALID_ARGUMENT", message)
        private fun unavailable(name: String): Nothing = throw SurfError("NO_WEBVIEW_FEATURE", "$name unavailable on this WebView")
        private fun stale() = SurfError("STALE_DOCUMENT", "The requested document is no longer current")
    }
}
