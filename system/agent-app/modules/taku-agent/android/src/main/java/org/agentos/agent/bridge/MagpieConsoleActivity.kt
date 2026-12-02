package org.agentos.agent.bridge

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * Hosts the on-device Magpie console (`http://127.0.0.1:3430`). The console URL carries Magpie's
 * admin key, so it never goes to a browser: this activity is not exported, only the system Taku
 * Assistant starts it (explicit intent, [EXTRA_URL]), and navigation stays on the console. Links
 * elsewhere open in the browser without the key. Android refuses WebView in the assistant's system
 * UID, which is why the console lives here.
 */
class MagpieConsoleActivity : Activity() {
  private var web: WebView? = null

  @SuppressLint("SetJavaScriptEnabled")
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val url = intent.getStringExtra(EXTRA_URL)?.let(Uri::parse)
    if (url == null || !isConsole(url)) {
      finish()
      return
    }
    val view = WebView(this)
    view.settings.javaScriptEnabled = true
    view.settings.domStorageEnabled = true
    view.settings.allowFileAccess = false
    view.settings.allowContentAccess = false
    view.settings.setSupportMultipleWindows(false)
    view.webViewClient = object : WebViewClient() {
      override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val target = request.url
        if (isConsole(target)) return false
        if (target.scheme == "https" || target.scheme == "http") {
          try {
            startActivity(Intent(Intent.ACTION_VIEW, target).addCategory(Intent.CATEGORY_BROWSABLE))
          } catch (_: Exception) {
            // No browser: stay on the console.
          }
        }
        return true
      }
    }
    setContentView(view)
    web = view
    view.loadUrl(url.toString())
  }

  @Deprecated("Activity back handling for API levels without OnBackInvokedCallback")
  override fun onBackPressed() {
    val view = web
    if (view != null && view.canGoBack()) view.goBack() else super.onBackPressed()
  }

  override fun onDestroy() {
    web?.apply {
      clearHistory()
      clearCache(true)
      destroy()
    }
    web = null
    // The console's session cookie is derived from the admin key; don't keep it after closing.
    if (isFinishing) CookieManager.getInstance().removeAllCookies(null)
    super.onDestroy()
  }

  companion object {
    const val EXTRA_URL = "org.agentos.agent.extra.MAGPIE_CONSOLE_URL"

    fun isConsole(uri: Uri): Boolean = uri.scheme == "http" && uri.encodedAuthority == "127.0.0.1:3430"
  }
}
