package org.taku.surf

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import kotlin.math.roundToInt

internal enum class SurfGlyph(val resource: Int) {
    BACK(R.drawable.ic_taku_arrow_left),
    FORWARD(R.drawable.ic_taku_arrow_right),
    RELOAD(R.drawable.ic_taku_refresh),
    TABS(R.drawable.ic_taku_copy),
    MORE(R.drawable.ic_taku_more),
    CLOSE(R.drawable.ic_taku_close),
    ADD(R.drawable.ic_taku_plus),
    GLOBE(R.drawable.ic_taku_internet),
    SETTINGS(R.drawable.ic_taku_settings),
    CODE(R.drawable.ic_taku_code),
    EXTERNAL(R.drawable.ic_taku_arrow_up_right_from_square),
}

internal class SurfStyle(private val context: Context) {
    val ink = context.getColor(R.color.taku_text_primary)
    val muted = context.getColor(R.color.taku_text_secondary)
    val wall = context.getColor(R.color.taku_surface_page)
    val surface = context.getColor(R.color.taku_surface_card)
    val control = context.getColor(R.color.taku_surface_control)
    val border = context.getColor(R.color.taku_border)
    val orange = context.getColor(R.color.taku_status_attention)
    val error = context.getColor(R.color.taku_status_error)
    val errorSurface = context.getColor(R.color.taku_status_error_surface)
    val heading = context.resources.getFont(R.font.space_grotesk_regular)
    val body = context.resources.getFont(R.font.hanken_grotesk_regular)
    val medium = context.resources.getFont(R.font.hanken_grotesk_medium)

    fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).roundToInt()

    fun shape(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    fun ripple(color: Int, radius: Int): RippleDrawable {
        val highlight = if (color == ink) 0x33FFFFFF else border
        return RippleDrawable(ColorStateList.valueOf(highlight), shape(color, radius), shape(Color.WHITE, radius))
    }

    fun text(value: CharSequence, size: Float = 16f, color: Int = ink, face: Typeface = body) =
        TextView(context).apply {
            text = value
            textSize = size
            typeface = face
            setTextColor(color)
        }

    fun action(label: CharSequence, primary: Boolean, onClick: () -> Unit) = Button(context).apply {
        text = label
        textSize = 16f
        typeface = medium
        isAllCaps = false
        letterSpacing = 0f
        setTextColor(if (primary) surface else ink)
        background = ripple(if (primary) ink else control, 12)
        stateListAnimator = null
        minimumWidth = dp(48)
        minimumHeight = dp(48)
        minHeight = dp(48)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        setOnClickListener { onClick() }
    }

    fun icon(glyph: SurfGlyph, label: CharSequence, onClick: () -> Unit) = ImageButton(context).apply {
        setImageResource(glyph.resource)
        imageTintList = ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(context.getColor(R.color.taku_content_400), ink),
        )
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(14), dp(14), dp(14), dp(14))
        minimumWidth = dp(48)
        minimumHeight = dp(48)
        background = ripple(Color.TRANSPARENT, 12)
        contentDescription = label
        tooltipText = label
        setOnClickListener { onClick() }
    }
}
