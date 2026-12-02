package org.taku.surf

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.StateSet
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import androidx.core.graphics.ColorUtils

internal class SurfChrome(context: Context, private val onAction: (Action) -> Unit) : LinearLayout(context) {
    data class Page(
        val sessionId: String?,
        val url: String?,
        val standalone: Standalone?,
        val state: PageState,
        val canBack: Boolean,
        val canForward: Boolean,
    )

    data class Standalone(val name: String, val origin: String)

    sealed interface PageState {
        data object Empty : PageState
        data object Ready : PageState
        data object Loading : PageState
        data class Failed(val message: String) : PageState
    }

    sealed interface Action {
        data class Navigate(val url: String) : Action
        data object Back : Action
        data object Forward : Action
        data object Reload : Action
        data object Tabs : Action
        data object Menu : Action
    }

    private val style = SurfStyle(context)
    private var page: Page? = null
    private var editingAddress = false

    private val address = Button(context).apply {
        isAllCaps = false
        letterSpacing = 0f
        textSize = 16f
        typeface = style.body
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        textDirection = TEXT_DIRECTION_LTR
        minHeight = style.dp(48)
        stateListAnimator = null
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), style.shape(style.control, 24, style.ink))
            addState(StateSet.WILD_CARD, style.ripple(style.control, 24))
        }
        setPaddingRelative(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
        setOnClickListener { beginAddressEdit() }
    }
    private val addressEditor = EditText(context).apply {
        hint = context.getText(R.string.surf_chrome_address)
        textSize = 16f
        typeface = style.body
        setTextColor(style.ink)
        setHintTextColor(style.muted)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setSingleLine(true)
        textDirection = TEXT_DIRECTION_LTR
        imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        minHeight = style.dp(48)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), style.shape(style.surface, 24, style.ink))
            addState(StateSet.WILD_CARD, style.shape(style.surface, 24, style.border))
        }
        setPaddingRelative(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
        setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_GO) return@setOnEditorActionListener false
            submitAddress()
            true
        }
        setOnKeyListener { _, keyCode, event ->
            if (keyCode != KeyEvent.KEYCODE_ENTER && keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER) return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) submitAddress()
            true
        }
    }
    private val addressEditRow = createAddressEditRow()

    private val appBack = icon(SurfGlyph.BACK, R.string.surf_chrome_back, Action.Back)
    private val appName = style.text("", 17f, face = style.medium).apply {
        isAccessibilityHeading = true
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
    }
    private val appOrigin = style.text("", 13f, style.muted).apply {
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        textDirection = TEXT_DIRECTION_LTR
    }
    private val appHeader = createAppHeader()

    private val loading = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        isIndeterminate = true
        indeterminateTintList = ColorStateList.valueOf(style.orange)
        contentDescription = context.getText(R.string.surf_chrome_loading)
    }

    private val back = icon(SurfGlyph.BACK, R.string.surf_chrome_back, Action.Back)
    private val forward = icon(SurfGlyph.FORWARD, R.string.surf_chrome_forward, Action.Forward)
    private val reload = icon(SurfGlyph.RELOAD, R.string.surf_chrome_reload, Action.Reload)
    private val dock = createDock()

    private val startPage = createStartPage()
    private val errorMessage = style.text("", 15f)
    private val errorReload = style.action(context.getText(R.string.surf_chrome_reload), primary = false) {
        onAction(Action.Reload)
    }
    private val pageError = createPageError()
    val body = FrameLayout(context).apply {
        setBackgroundColor(style.wall)
        addView(startPage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(pageError, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP).apply {
            setMargins(style.dp(12), style.dp(12), style.dp(12), style.dp(12))
        })
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(style.surface)
        isFocusableInTouchMode = true
        descendantFocusability = FOCUS_BEFORE_DESCENDANTS

        addView(address, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            setMargins(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
        })
        addView(addressEditRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(appHeader, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(FrameLayout(context).apply {
            setBackgroundColor(style.border)
            addView(loading, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }, LayoutParams(MATCH_PARENT, style.dp(2)))
        addView(body, LayoutParams(MATCH_PARENT, 0, 1f))
        addView(dock, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        render(Page(null, null, null, PageState.Empty, canBack = false, canForward = false))
    }

    fun render(page: Page) {
        val previous = this.page
        if (page == previous) return
        this.page = page

        if (previous == null || page.url != previous.url) {
            val url = page.url.orEmpty()
            address.text = url.ifEmpty { context.getString(R.string.surf_chrome_address) }
            address.setTextColor(if (url.isEmpty()) style.muted else style.ink)
        }
        if (page.standalone != previous?.standalone) {
            appName.text = page.standalone?.name.orEmpty()
            appOrigin.text = page.standalone?.origin.orEmpty()
            appOrigin.visibility = if (page.standalone?.origin.isNullOrEmpty()) GONE else VISIBLE
        }
        back.isEnabled = page.canBack
        appBack.isEnabled = page.canBack
        forward.isEnabled = page.canForward
        reload.isEnabled = page.sessionId != null && page.state != PageState.Empty
        loading.visibility = if (page.state == PageState.Loading) VISIBLE else INVISIBLE

        val failure = page.state as? PageState.Failed
        if (failure != null && page.state != previous?.state) {
            errorMessage.text = failure.message
            pageError.scrollTo(0, 0)
        }
        errorReload.visibility = if (page.sessionId != null) VISIBLE else GONE
        pageError.visibility = if (failure != null) VISIBLE else GONE

        if (editingAddress && (page.sessionId != previous?.sessionId || page.standalone != null)) {
            cancelAddressEdit()
        } else {
            updateChromeVisibility()
        }
    }

    fun cancelAddressEdit(): Boolean {
        if (!editingAddress) return false
        editingAddress = false
        requestFocus()
        addressEditor.windowInsetsController?.hide(WindowInsets.Type.ime())
        addressEditor.text.clear()
        updateChromeVisibility()
        return true
    }

    private fun beginAddressEdit() {
        val current = page ?: return
        if (editingAddress || current.standalone != null) return
        editingAddress = true
        addressEditor.setText(current.url.orEmpty())
        updateChromeVisibility()
        addressEditor.requestFocus()
        addressEditor.selectAll()
        addressEditor.windowInsetsController?.show(WindowInsets.Type.ime())
    }

    private fun submitAddress() {
        if (!editingAddress) return
        val url = addressEditor.text.toString()
        cancelAddressEdit()
        onAction(Action.Navigate(url))
    }

    private fun updateChromeVisibility() {
        val standalone = page?.standalone != null
        address.visibility = if (!standalone && !editingAddress) VISIBLE else GONE
        addressEditRow.visibility = if (editingAddress) VISIBLE else GONE
        appHeader.visibility = if (standalone) VISIBLE else GONE
        dock.visibility = if (!standalone && !editingAddress) VISIBLE else GONE
        startPage.visibility = if (page?.state == PageState.Empty && !standalone && !editingAddress) VISIBLE else GONE
    }

    private fun createAddressEditRow() = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPaddingRelative(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
        addView(addressEditor, LayoutParams(0, WRAP_CONTENT, 1f))
        val go = style.action(context.getText(R.string.surf_chrome_go), primary = true, ::submitAddress)
        val cancel = style.action(context.getText(R.string.surf_chrome_cancel), primary = false) { cancelAddressEdit() }
        for (button in arrayOf(go, cancel)) {
            button.minWidth = style.dp(48)
            button.setPaddingRelative(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
            addView(button, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = style.dp(8) })
        }
    }

    private fun createAppHeader() = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPaddingRelative(style.dp(4), style.dp(6), style.dp(4), style.dp(6))
        addView(appBack, LayoutParams(style.dp(48), style.dp(48)))
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            setPaddingRelative(style.dp(8), 0, style.dp(8), 0)
            addView(appName, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(appOrigin, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }, LayoutParams(0, WRAP_CONTENT, 1f))
        addView(icon(SurfGlyph.MORE, R.string.surf_chrome_more, Action.Menu), LayoutParams(style.dp(48), style.dp(48)))
    }

    private fun createDock() = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(View(context).apply { setBackgroundColor(style.border) }, LayoutParams(MATCH_PARENT, style.dp(1)))
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            addView(back, LayoutParams(0, style.dp(48), 1f))
            addView(forward, LayoutParams(0, style.dp(48), 1f))
            addView(reload, LayoutParams(0, style.dp(48), 1f))
            addView(icon(SurfGlyph.TABS, R.string.surf_chrome_tabs, Action.Tabs), LayoutParams(0, style.dp(48), 1f))
            addView(icon(SurfGlyph.MORE, R.string.surf_chrome_more, Action.Menu), LayoutParams(0, style.dp(48), 1f))
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun createStartPage() = ScrollView(context).apply {
        isFillViewport = true
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(style.dp(24), style.dp(16), style.dp(24), style.dp(16))
            addView(style.text(context.getText(R.string.app_name), 32f, face = style.heading).apply {
                isAccessibilityHeading = true
                gravity = Gravity.CENTER
            }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(style.action(context.getText(R.string.surf_chrome_enter_address), primary = true, ::beginAddressEdit),
                LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    topMargin = style.dp(16)
                })
        }, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun createPageError() = ScrollView(context).apply {
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        background = style.shape(ColorUtils.compositeColors(style.errorSurface, style.surface), 16)
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(style.dp(16), style.dp(12), style.dp(16), style.dp(12))
            addView(style.text(context.getText(R.string.surf_chrome_load_error), 18f, style.error, style.medium).apply {
                isAccessibilityHeading = true
            }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(errorMessage, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(4) })
            addView(errorReload, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = style.dp(8) })
        }, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun icon(glyph: SurfGlyph, label: Int, action: Action) =
        style.icon(glyph, context.getText(label)) { onAction(action) }

    private companion object {
        const val MATCH_PARENT = LayoutParams.MATCH_PARENT
        const val WRAP_CONTENT = LayoutParams.WRAP_CONTENT
    }
}
