package org.taku.surf

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView

internal class SurfPanels(private val activity: Activity, private val style: SurfStyle,
                          private val root: FrameLayout, private val chrome: ViewGroup) {
    data class Tab(val id: String, val title: String?, val url: String?)
    data class Item(val label: Int, val glyph: SurfGlyph, val enabled: Boolean = true, val action: () -> Unit)

    private var sheet: Sheet? = null
    val showingTabs get() = tabSheet != null
    private var tabSheet: TabSheet? = null

    fun dismiss(): Boolean {
        val current = sheet ?: return false
        root.removeView(current.overlay)
        chrome.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        chrome.descendantFocusability = current.previousFocusPolicy
        chrome.isFocusableInTouchMode = true
        current.previousFocus?.requestFocus()
        sheet = null
        tabSheet = null
        return true
    }

    fun selectTab(id: String?) {
        tabSheet?.select(id)
    }

    fun refreshTabs(entries: List<Tab>) {
        tabSheet?.render(entries)
    }

    fun tabs(
        entries: List<Tab>,
        selectedId: String?,
        open: (String) -> Unit,
        create: () -> Unit,
        close: (String, (List<Tab>) -> Unit) -> Unit,
        closeAll: (() -> Unit) -> Unit,
    ) {
        dismiss()
        val tabs = TabSheet(selectedId, open, create, close, closeAll)
        tabSheet = tabs
        tabs.show(entries)
    }

    fun menu(title: Int, groups: List<List<Item>>) {
        dismiss()
        val sheet = Sheet(title)
        groups.forEachIndexed { index, group ->
            if (index > 0) {
                sheet.rows.addView(View(activity).apply { setBackgroundColor(style.border) },
                    LinearLayout.LayoutParams(MATCH_PARENT, style.dp(1)).apply {
                        topMargin = style.dp(6)
                        bottomMargin = style.dp(6)
                    })
            }
            group.forEach { item ->
                val row = style.action(activity.getText(item.label), primary = false) {
                    dismiss()
                    item.action()
                }.apply {
                    background = style.ripple(Color.TRANSPARENT, 12)
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setPaddingRelative(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
                    val glyph = activity.getDrawable(item.glyph.resource)?.mutate()?.apply {
                        setBounds(0, 0, style.dp(20), style.dp(20))
                        setTint(style.ink)
                    }
                    setCompoundDrawablesRelative(glyph, null, null, null)
                    compoundDrawablePadding = style.dp(12)
                    isEnabled = item.enabled
                    if (!isEnabled) alpha = 0.45f
                }
                sheet.rows.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
        }
        sheet.show()
    }

    private inner class Sheet(title: Int, subtitle: TextView? = null, widthCapDp: Int? = null) {
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = style.shape(style.surface, 24)
            clipToOutline = true
            setPaddingRelative(style.dp(16), style.dp(16), style.dp(16), style.dp(16))
            isClickable = true
        }
        val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply {
            addView(rows, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val previousFocus = chrome.findFocus()
        val previousFocusPolicy = chrome.descendantFocusability
        val overlay = object : FrameLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                if (widthCapDp != null) {
                    column.layoutParams.width = minOf(View.MeasureSpec.getSize(widthMeasureSpec), style.dp(widthCapDp))
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            setBackgroundColor(0x66000000)
            setOnClickListener { dismiss() }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            accessibilityPaneTitle = activity.getText(title)
            isFocusableInTouchMode = true
            addView(column, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { if (widthCapDp != null) topMargin = style.dp(12) })
        }

        init {
            val heading = style.text(activity.getText(title), 24f, face = style.heading).apply {
                isAccessibilityHeading = true
            }
            val labels = if (subtitle == null) heading else LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(heading)
                addView(subtitle)
            }
            labels.setPaddingRelative(style.dp(8), 0, style.dp(8), 0)
            header.addView(labels, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            header.addView(style.icon(SurfGlyph.CLOSE, activity.getText(R.string.surf_done)) { dismiss() },
                LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
            column.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(8) })
            column.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
        }

        fun show() {
            sheet = this
            chrome.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            chrome.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            chrome.isFocusableInTouchMode = false
            chrome.isFocusable = false
            root.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            overlay.requestFocus()
        }
    }

    private inner class TabSheet(
        private var selectedId: String?,
        private val open: (String) -> Unit,
        create: () -> Unit,
        private val close: (String, (List<Tab>) -> Unit) -> Unit,
        closeAll: (() -> Unit) -> Unit,
    ) {
        private val count = style.text("", 14f, style.muted)
        private val sheet = Sheet(R.string.surf_chrome_tabs, count, widthCapDp = 560)
        private val rows = mutableMapOf<String, TabRow>()
        private var nextOrdinal = 1
        private val overflow = style.icon(SurfGlyph.MORE, activity.getText(R.string.surf_tab_actions)) {
            showTabActions(closeAll)
        }

        private val newTab = style.action(activity.getText(R.string.surf_new_tab), primary = true) {
            dismiss()
            create()
        }.apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            val plus = activity.getDrawable(SurfGlyph.ADD.resource)?.mutate()?.apply {
                setBounds(0, 0, style.dp(20), style.dp(20))
                setTint(style.surface)
            }
            setCompoundDrawablesRelative(plus, null, null, null)
            compoundDrawablePadding = style.dp(8)
        }

        init {
            sheet.header.addView(overflow, 1, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
            sheet.column.addView(View(activity).apply { setBackgroundColor(style.border) },
                LinearLayout.LayoutParams(MATCH_PARENT, style.dp(1)).apply {
                    topMargin = style.dp(8)
                    bottomMargin = style.dp(8)
                })
            sheet.column.addView(newTab, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        fun show(tabs: List<Tab>) {
            render(tabs)
            sheet.show()
        }

        private fun showTabActions(closeAll: (() -> Unit) -> Unit) {
            PopupMenu(activity, overflow, Gravity.END).apply {
                menu.add(R.string.surf_close_all_tabs)
                setOnMenuItemClickListener {
                    AlertDialog.Builder(activity, R.style.SurfPanelDialogTheme)
                        .setTitle(R.string.surf_close_all_tabs_confirm)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.surf_close_all_tabs) { _, _ ->
                            closeAll { if (tabSheet === this@TabSheet) this@SurfPanels.dismiss() }
                        }.show()
                    true
                }
                show()
            }
        }

        fun select(id: String?) {
            if (id == selectedId) return
            selectedId?.let(rows::get)?.setCurrent(false)
            selectedId = id
            id?.let(rows::get)?.setCurrent(true)
        }

        fun render(tabs: List<Tab>) {
            count.text = activity.resources.getQuantityString(R.plurals.surf_tab_count, tabs.size, tabs.size)
            overflow.visibility = if (tabs.isEmpty()) View.GONE else View.VISIBLE
            if (tabs.isNotEmpty() && rows.isEmpty()) sheet.rows.removeAllViews()

            val ids = tabs.mapTo(HashSet(tabs.size)) { it.id }
            val focused = rows.values.firstOrNull { it.container.hasFocus() }
            val focusIndex = focused?.let { sheet.rows.indexOfChild(it.container) } ?: -1
            val closeFocused = focused?.isCloseFocused == true
            val oldRows = rows.iterator()
            while (oldRows.hasNext()) {
                val (id, row) = oldRows.next()
                if (id !in ids) {
                    sheet.rows.removeView(row.container)
                    oldRows.remove()
                }
            }
            if (tabs.isEmpty()) {
                if (sheet.rows.childCount == 0) {
                    sheet.rows.addView(style.text(activity.getText(R.string.surf_no_tabs), color = style.muted).apply {
                        setPaddingRelative(style.dp(8), style.dp(12), style.dp(8), style.dp(12))
                    })
                }
                if (focused != null) newTab.requestFocus()
                return
            }

            val scrollY = sheet.scroll.scrollY
            val anchor = if (scrollY > 0) rows.values.asSequence()
                .filter { it.container.bottom > scrollY }
                .minByOrNull { it.container.top } else null
            val anchorOffset = anchor?.let { it.container.top - scrollY } ?: 0

            tabs.forEachIndexed { index, tab ->
                val existing = rows[tab.id]
                val row = if (existing != null && existing.tab == tab) existing else {
                    existing?.let { sheet.rows.removeView(it.container) }
                    TabRow(tab, existing?.ordinal ?: nextOrdinal++).also {
                        if (tab.id == selectedId) it.setCurrent(true)
                        rows[tab.id] = it
                    }
                }
                val view = row.container
                if (sheet.rows.getChildAt(index) !== view) {
                    if (view.parent != null) sheet.rows.removeView(view)
                    sheet.rows.addView(view, index, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                }
            }
            val nameCounts = rows.values.groupingBy { it.baseLabel }.eachCount()
            rows.values.forEach { it.updateLabel(nameCounts.getValue(it.baseLabel) > 1) }

            if (anchor != null || focused != null && !focused.container.hasFocus()) {
                val observer = sheet.rows.viewTreeObserver
                observer.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        observer.removeOnPreDrawListener(this)
                        if (tabSheet === this@TabSheet) {
                            if (anchor != null) {
                                rows[anchor.tab.id]?.let { sheet.scroll.scrollTo(0, it.container.top - anchorOffset) }
                            }
                            if (focused != null && !focused.container.hasFocus()) {
                                val next = rows[focused.tab.id] ?: rows[tabs[focusIndex.coerceIn(0, tabs.lastIndex)].id]
                                next?.focus(closeFocused)
                            }
                        }
                        return true
                    }
                })
            }
        }

        private inner class TabRow(val tab: Tab, val ordinal: Int) {
            private val title = tab.title?.replace(titleSeparators, " ")?.trim()?.takeIf(String::isNotEmpty)
            private val address = tab.url
            val baseLabel = title ?: address ?: activity.getString(R.string.surf_blank_page)
            private val label = line(style.text(baseLabel, face = style.medium), address = title == null && address != null)
            private val currentLabel = activity.getText(R.string.surf_current_tab)
            private val currentMark = style.text(currentLabel, 12f, style.ink, style.medium).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = View.GONE
            }
            private val select = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = style.dp(52)
                background = style.ripple(Color.TRANSPARENT, 12)
                setPaddingRelative(style.dp(8), style.dp(6), style.dp(8), style.dp(6))
                isFocusable = true
                isScreenReaderFocusable = true
                setOnClickListener {
                    dismiss()
                    open(tab.id)
                }
                val details = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(currentMark)
                    addView(label)
                    if (title != null && address != null && address != title) {
                        addView(line(style.text(address, 14f, style.muted), address = true))
                    }
                }
                addView(details, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }
            private val closeButton = style.icon(SurfGlyph.CLOSE, activity.getString(R.string.surf_close_tab, baseLabel)) {
                close(tab.id) { tabs ->
                    if (tabSheet === this@TabSheet) render(tabs)
                }
            }
            val container = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(select, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(closeButton, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
            }

            val isCloseFocused get() = closeButton.hasFocus()

            fun focus(close: Boolean) {
                (if (close) closeButton else select).requestFocus()
            }

            fun updateLabel(duplicate: Boolean) {
                val text = if (duplicate) activity.getString(R.string.surf_duplicate_tab, baseLabel, ordinal) else baseLabel
                if (label.text == text) return
                label.text = text
                val closeLabel = activity.getString(R.string.surf_close_tab, text)
                closeButton.contentDescription = closeLabel
                closeButton.tooltipText = closeLabel
            }

            fun setCurrent(current: Boolean) {
                container.background = if (current) style.shape(style.control, 12) else null
                select.stateDescription = if (current) currentLabel else null
                currentMark.visibility = if (current) View.VISIBLE else View.GONE
            }

            private fun line(view: TextView, address: Boolean) = view.apply {
                maxLines = 1
                ellipsize = if (address) TextUtils.TruncateAt.MIDDLE else TextUtils.TruncateAt.END
                if (address) textDirection = View.TEXT_DIRECTION_LTR
            }
        }
    }

    private companion object {
        val titleSeparators = Regex("[\\p{Cc}\\p{Z}\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]+")
    }
}
