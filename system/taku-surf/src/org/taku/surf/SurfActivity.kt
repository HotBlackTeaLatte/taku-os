package org.taku.surf

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.Executors

class SurfActivity : Activity() {
    internal val displayId: Int get() = display?.displayId ?: android.view.Display.INVALID_DISPLAY
    internal val shown: Boolean get() = resumed && root.isShown && !isFinishing && !isDestroyed
    internal var selectedId: String? = null
        private set
    private var resumed = false
    private lateinit var browser: SurfBrowser
    private lateinit var root: FrameLayout
    private lateinit var chrome: SurfChrome
    private lateinit var style: SurfStyle
    private lateinit var panels: SurfPanels
    private var settingsPage: SurfSettingsPage? = null
    private var attached: SurfTarget? = null
    private var restoredId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        browser = SurfBrowser.get(this)
        restoredId = savedInstanceState?.getString("sessionId")
        style = SurfStyle(this)
        root = FrameLayout(this)
        chrome = SurfChrome(this, ::onChromeAction)
        root.addView(chrome, FrameLayout.LayoutParams(-1, -1))
        panels = SurfPanels(this, style, root, chrome)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val safe = insets.getInsets(WindowInsets.Type.systemBars() or
                WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            WindowInsets.CONSUMED
        }
        setContentView(root)
        root.requestApplyInsets()
        refreshChrome()
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            ) { handleBack() }
        }
        openIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openIntent(intent)
    }

    override fun onPostResume() {
        super.onPostResume()
        resumed = true
        attached?.view?.onResume()
    }

    override fun onPause() {
        resumed = false
        attached?.view?.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("sessionId", selectedId)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        panels.dismiss()
        browser.detach(this)
        super.onDestroy()
    }

    @Deprecated("Used for Android versions without predictive back")
    override fun onBackPressed() = handleBack()

    internal fun select(id: String?, target: SurfTarget?) {
        selectedId = id
        if (attached !== target) {
            attached?.let { detach(it) }
            attached = target
            if (target != null) {
                (target.view.parent as? ViewGroup)?.removeView(target.view)
                chrome.body.addView(target.view, 0, FrameLayout.LayoutParams(-1, -1))
                if (resumed) target.view.onResume() else target.view.onPause()
            }
        }
        panels.selectTab(id)
        refreshChrome()
    }

    internal fun detach(target: SurfTarget, pause: Boolean = true) {
        if (attached !== target) return
        if (pause) target.view.onPause()
        chrome.body.removeView(target.view)
        attached = null
    }

    internal fun confirmShown(id: String, guard: () -> Unit, reply: SurfReply) {
        val deadline = SystemClock.uptimeMillis() + 5000
        val check = object : Runnable {
            override fun run() {
                deliver(reply) {
                    guard()
                    if (selectedId != id || isFinishing || isDestroyed) {
                        surfFail("DISPLAY_REQUIRED", "Session is no longer shown")
                    }
                    if (shown && attached?.view?.isShown == true && chrome.body.width > 0 && chrome.body.height > 0) {
                        reply.ok(JSONObject().put("sessionId", id).put("status", "shown").put("displayId", displayId))
                    } else if (SystemClock.uptimeMillis() >= deadline) {
                        surfFail("TIMEOUT", "Surf did not confirm visibility")
                    } else {
                        chrome.postDelayed(this, 50)
                    }
                }
            }
        }
        chrome.post(check)
    }

    internal fun refreshChrome() {
        val target = browser.currentTarget(this)
        settingsPage?.showApplied(target?.appliedUserAgent)
        val history = target?.view?.copyBackForwardList()
        val standalone = browser.webAppChrome(this)?.let {
            SurfChrome.Standalone(it.name, surfOrigin(it.startUrl).orEmpty())
        }
        val failure = target?.failure
        val state = when {
            selectedId == null -> SurfChrome.PageState.Empty
            target == null -> SurfChrome.PageState.Failed(getString(R.string.surf_page_closed))
            failure != null -> SurfChrome.PageState.Failed(failure)
            target.status == "loading" -> SurfChrome.PageState.Loading
            target.url == null -> SurfChrome.PageState.Empty
            else -> SurfChrome.PageState.Ready
        }
        chrome.render(SurfChrome.Page(
            sessionId = selectedId,
            url = target?.displayUrl?.takeUnless { it == "about:blank" },
            standalone = standalone,
            state = state,
            canBack = history != null && history.currentIndex > 0,
            canForward = history != null && history.currentIndex + 1 < history.size,
        ))
    }

    internal fun onCommand(result: Result<JSONObject>) {
        result.onFailure { error ->
            if (!isFinishing && !isDestroyed) {
                Toast.makeText(this, (error as? SurfError)?.message ?: getString(R.string.surf_operation_failed),
                    Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openIntent(intent: Intent) {
        val token = intent.getStringExtra(LAUNCH_TOKEN).takeIf { intent.action == SHOW_SESSION }
        val externalUrl = intent.dataString.takeIf { intent.action == Intent.ACTION_VIEW } ?: if (intent.action == Intent.ACTION_VIEW) "" else null
        browser.attach(this, token, externalUrl, restoredId)
        restoredId = null
    }

    private fun onChromeAction(action: SurfChrome.Action) {
        when (action) {
            is SurfChrome.Action.Navigate -> {
                if (selectedId == null) newSession(action.url)
                else sessionCommand("sessions/navigate", JSONObject().put("url", action.url))
            }
            SurfChrome.Action.Back -> sessionCommand("sessions/back")
            SurfChrome.Action.Forward -> sessionCommand("sessions/forward")
            SurfChrome.Action.Reload -> sessionCommand("sessions/reload")
            SurfChrome.Action.Tabs -> sessions()
            SurfChrome.Action.Menu -> menu()
        }
    }

    private fun handleBack() {
        if (panels.dismiss() || showBrowser()) return
        if (chrome.cancelAddressEdit()) return
        if (browser.currentTarget(this)?.view?.canGoBack() == true) sessionCommand("sessions/back") else finish()
    }

    private fun call(method: String, args: JSONObject = JSONObject(), success: (JSONObject) -> Unit = {}) {
        browser.call(method, args, this) uiReply@ { result ->
            if (isFinishing || isDestroyed) return@uiReply
            result.onSuccess(success).onFailure { onCommand(result) }
        }
    }

    private fun sessionCommand(method: String, args: JSONObject = JSONObject(), success: (JSONObject) -> Unit = {}) {
        selectedId?.let { call(method, args.put("sessionId", it), success) }
    }

    private fun newSession(url: String?) {
        val args = JSONObject()
        if (url != null) args.put("url", url)
        call("sessions/create", args) { showSession(it.getString("sessionId")) }
    }

    private fun showSession(id: String) = call("sessions/show", JSONObject().put("sessionId", id))

    private fun listTabs(receive: (List<SurfPanels.Tab>) -> Unit) = call("sessions/list") { result ->
        val current = browser.currentTarget(this)
        val entries = result.getJSONArray("sessions").objects().sortedWith(
            compareByDescending<JSONObject> { it.getString("sessionId") == selectedId }
                .thenByDescending { it.getLong("lastUsedAt") },
        )
        receive(entries.map { entry ->
            val id = entry.getString("sessionId")
            val listedUrl = entry.opt("url") as? String
            val url = if (current?.sessionId == id) current.displayUrl else listedUrl
            val trustedUrl = url?.takeIf { surfOrigin(it) != null }?.let { URI(it).toASCIIString() }
            val title = (entry.opt("title") as? String)?.takeIf { trustedUrl != null && it != url && url == listedUrl }
            SurfPanels.Tab(id, title, trustedUrl)
        })
    }

    private fun sessions() = listTabs { entries ->
        panels.tabs(entries, selectedId, ::showSession, { newSession(null) }, close = { id, updated ->
            call("sessions/close", JSONObject().put("sessionId", id)) { listTabs(updated) }
        }, closeAll = { closed ->
            call("sessions/closeAll") { closed() }
        })
    }

    internal fun refreshTabs() {
        if (panels.showingTabs) listTabs(panels::refreshTabs)
    }

    private fun menu() {
        val target = browser.currentTarget(this)
        val groups = buildList {
            if (browser.webAppChrome(this@SurfActivity) != null) {
                add(listOf(
                    SurfPanels.Item(R.string.surf_open_in_browser, SurfGlyph.EXTERNAL) {
                        sessionCommand("sessions/showBrowserChrome") { refreshChrome() }
                    },
                    SurfPanels.Item(R.string.surf_chrome_reload, SurfGlyph.RELOAD) { sessionCommand("sessions/reload") },
                ))
            }
            add(listOf(
                SurfPanels.Item(R.string.surf_add_to_home, SurfGlyph.ADD,
                    enabled = target?.documentId != null && target.url != null) { target?.let(::inspect) },
                SurfPanels.Item(R.string.surf_installed_websites, SurfGlyph.GLOBE, action = ::installedWebsites),
            ))
            add(listOf(
                SurfPanels.Item(R.string.surf_settings, SurfGlyph.SETTINGS, action = ::settings),
                SurfPanels.Item(R.string.surf_developer_tools, SurfGlyph.CODE, action = ::developerTools),
            ))
        }
        panels.menu(R.string.surf_chrome_more, groups)
    }

    private fun developerTools() {
        val target = browser.currentTarget(this)
        panels.menu(R.string.surf_developer_tools, listOf(listOf(
            SurfPanels.Item(R.string.surf_page_tools, SurfGlyph.CODE, enabled = target != null) {
                target?.let(::pageTools)
            },
            SurfPanels.Item(R.string.surf_diagnostics, SurfGlyph.SETTINGS) {
                call("capabilities") { message(getText(R.string.surf_webview_diagnostics), it.toString(2)) }
            },
        )))
    }

    private fun settings() {
        val page = SurfSettingsPage(this, style, { showBrowser() }) { override, complete ->
            browser.call("settings/set", JSONObject().put("userAgentOverride", override ?: JSONObject.NULL), this,
                reply = complete)
        }
        settingsPage = page
        chrome.visibility = View.GONE
        root.addView(page, FrameLayout.LayoutParams(-1, -1))
        page.requestFocus()
        refreshSettings()
    }

    internal fun refreshSettings() {
        val page = settingsPage ?: return
        call("settings/read") { result ->
            if (settingsPage === page) {
                page.render(result)
                page.showApplied(browser.currentTarget(this)?.appliedUserAgent)
            }
        }
    }

    internal fun showBrowser(): Boolean {
        val page = settingsPage ?: return false
        getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(page.windowToken, 0)
        settingsPage = null
        root.removeView(page)
        chrome.visibility = View.VISIBLE
        chrome.requestFocus()
        return true
    }

    private fun pageTools(target: SurfTarget) {
        val document = target.documentId
        val actions = arrayOf(getText(R.string.surf_evaluate_js), getText(R.string.surf_add_start_script),
            getText(R.string.surf_registered_scripts))
        dialog().setTitle(R.string.surf_page_tools).setItems(actions) { _, which ->
            if (which == 2) {
                scripts(target)
            } else if (document == null) {
                onCommand(Result.failure(SurfError("DOCUMENT_NOT_READY", getString(R.string.surf_wait_for_page))))
            } else if (which == 0) {
                input(actions[which]) { expression ->
                    cdp(target, "Runtime.evaluate", document,
                        JSONObject().put("expression", expression).put("returnByValue", true)) {
                        message(getText(R.string.surf_evaluation_result), (it.optJSONObject("exceptionDetails") ?: it).toString(2))
                    }
                }
            } else {
                input(actions[which]) { source ->
                    cdp(target, "Page.addScriptToEvaluateOnNewDocument", document, JSONObject().put("source", source)) {
                        scripts(target)
                    }
                }
            }
        }.show()
    }

    private fun scripts(target: SurfTarget): Unit = call("scripts/list", JSONObject().put("targetId", target.id)) { result ->
        val scripts = result.getJSONArray("scripts").objects()
        dialog().setTitle(R.string.surf_registered_scripts)
            .setItems(scripts.map { "${it.getString("origin")}\n${it.getString("source").take(100)}" }.toTypedArray()) { _, which ->
                val row = scripts[which]
                dialog().setTitle(row.getString("origin")).setMessage(row.getString("source"))
                    .setPositiveButton(R.string.surf_remove) { _, _ ->
                        cdp(target, "Page.removeScriptToEvaluateOnNewDocument", null,
                            JSONObject().put("identifier", row.getString("identifier"))) { scripts(target) }
                    }.setNegativeButton(R.string.surf_done, null).show()
            }.setNegativeButton(R.string.surf_done, null).show()
    }

    private fun cdp(target: SurfTarget, method: String, document: String?, params: JSONObject, success: (JSONObject) -> Unit) {
        val request = JSONObject().put("id", 1).put("method", method).put("params", params)
        val args = JSONObject().put("targetId", target.id).put("request", request)
        if (document != null) args.put("documentId", document)
        call("cdp/send", args) { response ->
            val error = response.optJSONObject("error")
            if (error != null) message(getText(R.string.surf_page_operation_failed), error.getString("message"))
            else success(response.getJSONObject("result"))
        }
    }

    private fun inspect(target: SurfTarget) {
        val document = target.documentId ?: return
        call("webapps/inspect", JSONObject().put("sessionId", target.sessionId).put("documentId", document)) { candidate ->
            val id = candidate.getString("candidateId")
            val title = if (candidate.getString("kind") == "pwa") R.string.surf_install_web_app else R.string.surf_add_shortcut
            val name = candidate.getString("name")
            val icon = ImageView(this).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val view = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(style.dp(20), style.dp(12), style.dp(20), style.dp(12))
                addView(icon, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
                addView(style.text("").apply {
                    val reasons = listOfNotNull(candidate.opt("manifestReason") as? String, candidate.opt("iconReason") as? String)
                    text = (listOf(name, candidate.getString("origin")) + reasons).joinToString("\n")
                })
            }
            val dialog = dialog().setTitle(title).setView(view)
                .setPositiveButton(R.string.surf_add_to_home) { _, _ ->
                    call("webapps/install", JSONObject().put("candidateId", id)) {
                        Toast.makeText(this, R.string.surf_added_to_home, Toast.LENGTH_SHORT).show()
                    }
                }.setNegativeButton(android.R.string.cancel, null).show()
            (candidate.opt("icon") as? String)?.let { image ->
                icons.execute {
                    val bitmap = runCatching {
                        val bytes = Base64.decode(image, Base64.DEFAULT)
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }.getOrNull()
                    runOnUiThread { if (dialog.isShowing && bitmap != null) icon.setImageBitmap(bitmap) }
                }
            }
        }
    }

    private fun installedWebsites() = call("webapps/list") { result ->
        val apps = result.getJSONArray("webApps").objects()
        dialog().setTitle(R.string.surf_installed_websites)
            .setItems(apps.map { "${it.getString("name")}\n${it.getString("origin")}" }.toTypedArray()) { _, which ->
                val app = apps[which]
                val args = JSONObject().put("webAppId", app.getString("webAppId"))
                dialog().setTitle(app.getString("name"))
                    .setItems(arrayOf(getText(R.string.surf_open), getText(R.string.surf_remove_from_home))) { _, action ->
                        if (action == 0) call("webapps/open", args) else call("webapps/remove", args)
                    }.show()
            }.setNegativeButton(R.string.surf_done, null).show()
    }

    private fun input(title: CharSequence, value: String = "", singleLine: Boolean = false, submit: (String) -> Unit) {
        val edit = EditText(this).apply {
            setSingleLine(singleLine)
            setText(value)
        }
        dialog().setTitle(title).setView(edit)
            .setPositiveButton(R.string.surf_submit) { _, _ -> submit(edit.text.toString()) }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun message(title: CharSequence, text: String) {
        dialog().setTitle(title).setMessage(text).setPositiveButton(R.string.surf_done, null).show()
    }

    private fun JSONArray.objects() = List(length()) { getJSONObject(it) }
    private fun dialog() = AlertDialog.Builder(this, R.style.SurfPanelDialogTheme)

    companion object {
        internal const val SHOW_SESSION = "org.taku.surf.SHOW_SESSION"
        internal const val LAUNCH_TOKEN = "launchToken"
        private val icons = Executors.newSingleThreadExecutor()
    }
}
