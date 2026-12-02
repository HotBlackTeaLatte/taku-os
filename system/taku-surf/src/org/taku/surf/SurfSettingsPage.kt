package org.taku.surf

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import org.json.JSONObject

internal class SurfSettingsPage(
    context: Context,
    private val style: SurfStyle,
    back: () -> Unit,
    private val write: (String?, SurfReply) -> Unit,
) : LinearLayout(context) {
    private val default = style.text("", 16f)
    private val effective = style.text("", 16f)
    private val applied = style.text("", 16f)
    private var savedText: String? = null
    private var hasOverride = false
    private var saving = false
    private val editor = EditText(context).apply {
        hint = context.getText(R.string.surf_custom_ua)
        typeface = style.body
        textSize = 16f
        setTextColor(style.ink)
        setHintTextColor(style.muted)
        textDirection = TEXT_DIRECTION_LTR
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE
        minLines = 2
        maxLines = 5
        background = style.shape(style.surface, 12, style.border)
        setPaddingRelative(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
    }
    private val save = style.action(context.getText(R.string.surf_ua_save), primary = true) { submit(editor.text.toString()) }
    private val restore = style.action(context.getText(R.string.surf_ua_restore), primary = false) { submit(null) }

    init {
        orientation = VERTICAL
        setBackgroundColor(style.wall)
        isFocusableInTouchMode = true
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(style.surface)
            addView(style.icon(SurfGlyph.BACK, context.getText(R.string.surf_chrome_back), back),
                LayoutParams(style.dp(48), style.dp(48)))
            addView(style.text(context.getText(R.string.surf_settings), 24f, face = style.heading).apply {
                isAccessibilityHeading = true
            })
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(ScrollView(context).apply {
            addView(LinearLayout(context).apply {
                orientation = VERTICAL
                setPaddingRelative(style.dp(20), style.dp(16), style.dp(20), style.dp(24))
                addView(style.text(context.getText(R.string.surf_user_agent), 22f, face = style.heading).apply {
                    isAccessibilityHeading = true
                })
                value(R.string.surf_ua_default, default)
                value(R.string.surf_ua_effective, effective)
                value(R.string.surf_ua_applied, applied)
                addView(style.text(context.getText(R.string.surf_ua_reload_hint), 14f, style.muted), spaced(8))
                addView(editor, spaced(16))
                addView(save, spaced(12))
                addView(restore, spaced(8))
            })
        }, LayoutParams(MATCH_PARENT, 0, 1f))
        showApplied(null)
        updateActions()
    }

    fun render(result: JSONObject) {
        val override = result.opt("userAgentOverride") as? String
        val current = result.getString("effectiveUserAgent")
        val previous = savedText
        default.text = result.getString("defaultUserAgent")
        effective.text = current
        savedText = override ?: current
        hasOverride = override != null
        if (previous == null || editor.text.toString() == previous) {
            if (editor.text.toString() != savedText) editor.setText(savedText)
        }
        updateActions()
    }

    fun showApplied(value: String?) {
        val agent = value ?: context.getText(R.string.surf_ua_no_tab)
        if (applied.text != agent) applied.text = agent
    }

    private fun submit(override: String?) {
        saving = true
        editor.error = null
        updateActions()
        write(override) { result ->
            saving = false
            if (isAttachedToWindow) {
                result.onSuccess {
                    render(it)
                    editor.setText(savedText)
                }.onFailure { error ->
                    editor.error = (error as? SurfError)?.message ?: context.getString(R.string.surf_operation_failed)
                }
                updateActions()
            }
        }
    }

    private fun updateActions() {
        val ready = !saving && savedText != null
        editor.isEnabled = ready
        save.isEnabled = ready
        restore.isEnabled = ready && hasOverride
        save.alpha = if (save.isEnabled) 1f else 0.45f
        restore.alpha = if (restore.isEnabled) 1f else 0.45f
    }

    private fun LinearLayout.value(label: Int, value: android.widget.TextView) {
        addView(style.text(context.getText(label), 15f, style.muted, style.medium), spaced(16))
        value.textDirection = TEXT_DIRECTION_LTR
        addView(value, spaced(4))
    }

    private fun spaced(top: Int) = LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(top) }
}
