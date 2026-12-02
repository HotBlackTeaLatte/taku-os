package org.taku.surf

import android.graphics.Bitmap
import android.net.http.SslError
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject

internal class SurfTarget(
    val sessionId: String,
    val host: SurfActivity,
    val appliedUserAgent: String,
    private val browser: SurfBrowser,
) {
    val id = newSurfId()
    val view = WebView(host)
    val page: SurfPage
    var documentId: String? = null
        private set
    var url: String? = null
        private set
    var status = "loading"
        private set
    var failure: String? = null
        private set
    var lastUsed = 0L
    private var pendingGet: String? = null
    private var currentGet: String? = null
    private var loadingUrl: String? = null
    val displayUrl: String? get() = if (status == "loading" || status == "failed") loadingUrl ?: url else url
    private var alive = true

    init {
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = true
            userAgentString = appliedUserAgent
        }
        page = SurfPage(view)
        view.webViewClient = Client()
        view.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) {
                if (alive && status == "ready") browser.pageUpdated(this@SurfTarget, title?.take(512))
            }
        }
    }

    fun load(url: String?) {
        if (fragmentOnly(url)) {
            view.loadUrl(checkNotNull(url))
            return
        }
        begin(url)
        pendingGet = url
        view.loadUrl(url ?: "about:blank")
    }

    fun go(offset: Int) {
        val history = view.copyBackForwardList()
        val index = history.currentIndex + offset
        if (index !in 0 until history.size) surfFail("NO_HISTORY", "No history entry")
        val next = httpSurfUrl(history.getItemAtIndex(index).url)
        if (!fragmentOnly(next)) begin(next)
        view.goBackOrForward(offset)
    }

    fun reload() {
        val knownGet = currentGet
        begin(url)
        pendingGet = knownGet
        view.reload()
    }

    fun history(): JSONObject {
        val history = view.copyBackForwardList()
        val entries = JSONArray()
        for (index in 0 until history.size) {
            val item = history.getItemAtIndex(index)
            entries.put(JSONObject().put("id", index).putNullable("url", item.url)
                .putNullable("userTypedURL", item.originalUrl).putNullable("title", item.title)
                .put("transitionType", "other"))
        }
        return JSONObject().put("currentIndex", history.currentIndex).put("entries", entries)
    }

    fun destroy(rendererGone: Boolean = false) {
        alive = false
        page.destroy()
        host.detach(this, pause = !rendererGone)
        if (!rendererGone) view.stopLoading()
        view.destroy()
    }

    private fun fragmentOnly(next: String?): Boolean = status == "ready" && next != null && url != next &&
        url?.substringBefore('#') == next.substringBefore('#')

    private fun begin(requested: String? = null) {
        documentId = null
        status = "loading"
        failure = null
        currentGet = null
        pendingGet = null
        loadingUrl = requested
        page.onPageStarted()
        browser.targetChanged(this)
    }

    private fun sameRequest(first: String?, second: String?): Boolean = first != null && second != null &&
        first.substringBefore('#') == second.substringBefore('#')

    private fun fail(requested: String?, message: String) {
        if (status == "failed" && sameRequest(loadingUrl, requested)) return
        loadingUrl = requested
        documentId = null
        status = "failed"
        failure = message
        pendingGet = null
        currentGet = null
        page.onPageStarted()
        browser.targetChanged(this)
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!alive) return true
            val url = httpSurfUrl(request.url.toString()) ?: return true
            if (request.isForMainFrame) {
                browser.checkAppScope(this@SurfTarget, url)
                if (!fragmentOnly(url)) {
                    begin(url)
                    if (request.method == "GET") pendingGet = url
                }
            }
            return false
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (!alive) return
            val started = httpSurfUrl(url) ?: url
            // Chromium may emit a synthetic start for the error page after reporting the failure.
            if (status == "failed" && sameRequest(loadingUrl, started)) return
            if (status != "loading") begin(started)
            loadingUrl = started
            if (pendingGet != started) pendingGet = null
            httpSurfUrl(url)?.let { browser.checkAppScope(this@SurfTarget, it) }
            browser.targetChanged(this@SurfTarget)
        }

        override fun onPageCommitVisible(view: WebView, url: String?) {
            if (!alive || status != "loading") return
            val committed = httpSurfUrl(url)
            if (loadingUrl != (committed ?: url)) return
            if (committed == null && url != "about:blank") {
                fail(url, "The page could not be opened")
                return
            }
            val document = newSurfId()
            this@SurfTarget.url = committed
            documentId = document
            status = "ready"
            currentGet = pendingGet?.takeIf { it == committed }
            loadingUrl = null
            pendingGet = null
            if (committed != null) {
                page.onPageCommitVisible(committed, document)
                browser.checkAppScope(this@SurfTarget, committed)
            }
            browser.pageUpdated(this@SurfTarget, view.title?.take(512), currentGet)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            val changed = httpSurfUrl(url)
            if (!alive || status != "ready" || changed == null || changed == this@SurfTarget.url) return
            val confirmed = currentGet?.let { fragmentOnly(changed) }
            this@SurfTarget.url = changed
            browser.checkAppScope(this@SurfTarget, changed)
            if (confirmed == true) {
                currentGet = changed
                browser.pageUpdated(this@SurfTarget, null, changed)
            } else {
                currentGet = null
                browser.targetChanged(this@SurfTarget)
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!alive || !request.isForMainFrame) return
            val url = request.url.toString().let { httpSurfUrl(it) ?: it }
            val message = if (error.errorCode == ERROR_FAILED_SSL_HANDSHAKE) "Secure connection refused: TLS handshake failed"
                else "Page load failed (${error.errorCode})"
            fail(url, message)
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (!alive || !request.isForMainFrame) return
            val url = request.url.toString().let { httpSurfUrl(it) ?: it }
            fail(url, "The server returned HTTP ${response.statusCode}")
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            val url = httpSurfUrl(error.url)
            if (alive && status == "loading" && sameRequest(loadingUrl, url)) {
                fail(url, certificateError(error))
            }
        }

        private fun certificateError(error: SslError): String {
            val reason = when (error.primaryError) {
                SslError.SSL_EXPIRED -> "the certificate has expired"
                SslError.SSL_IDMISMATCH -> "the certificate does not match the site"
                SslError.SSL_UNTRUSTED -> "the certificate is not trusted"
                SslError.SSL_NOTYETVALID -> "the certificate is not yet valid"
                SslError.SSL_DATE_INVALID -> "the certificate dates are invalid"
                else -> "the certificate is invalid"
            }
            return "Secure connection refused: $reason"
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (alive) browser.rendererGone(this@SurfTarget)
            return true
        }
    }
}
