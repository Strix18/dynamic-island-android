package dev.island

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min

internal object Palette {
    const val WHITE = 0xFFFFFFFF.toInt()
    const val SECONDARY = 0x99FFFFFF.toInt()
    const val TRACK = 0x33FFFFFF
    const val GREEN = 0xFF30D158.toInt()
    const val RED = 0xFFFF453A.toInt()
    const val ORANGE = 0xFFFF9F0A.toInt()
    const val SURFACE = 0xFF2C2C2E.toInt()
}

internal fun Context.dp(v: Number): Float = v.toFloat() * resources.displayMetrics.density
internal fun Context.dpi(v: Number): Int = (dp(v) + 0.5f).toInt()
internal fun View.dp(v: Number): Float = context.dp(v)
internal fun View.dpi(v: Number): Int = context.dpi(v)

internal fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
internal fun clamp01(v: Float) = v.coerceIn(0f, 1f)

/** Clips a view to rounded corners; null radius makes a circle. */
internal fun View.roundCorners(radiusDp: Float?) {
    outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            val r = radiusDp?.let { view.dp(it) } ?: (min(view.width, view.height) / 2f)
            outline.setRoundRect(0, 0, view.width, view.height, r)
        }
    }
    clipToOutline = true
}

internal fun Context.label(sp: Float, color: Int, weight: Int = 400, lines: Int = 1) = TextView(this).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    setTextColor(color)
    typeface = Typeface.create(Typeface.DEFAULT, weight, false)
    if (lines == 1) setSingleLine(true) else maxLines = lines
    ellipsize = TextUtils.TruncateAt.END
    includeFontPadding = false
}

internal fun Context.icon(res: Int, tint: Int) = ImageView(this).apply {
    setImageResource(res)
    imageTintList = ColorStateList.valueOf(tint)
}

internal fun oval(color: Int) = GradientDrawable().apply {
    shape = GradientDrawable.OVAL
    setColor(color)
}

private fun ripple() = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, oval(Color.WHITE))

/** Round filled button, e.g. answer / decline. */
internal fun Context.circleButton(res: Int, bg: Int, padDp: Int) = ImageView(this).apply {
    setImageResource(res)
    imageTintList = ColorStateList.valueOf(Palette.WHITE)
    background = oval(bg)
    foreground = ripple()
    val p = dpi(padDp)
    setPadding(p, p, p, p)
    isClickable = true
}

/** Icon-only button, e.g. play / skip. */
internal fun Context.plainButton(res: Int, padDp: Int) = ImageView(this).apply {
    setImageResource(res)
    imageTintList = ColorStateList.valueOf(Palette.WHITE)
    background = ripple()
    val p = dpi(padDp)
    setPadding(p, p, p, p)
    isClickable = true
}

private val NO_ART = Any()

internal fun ImageView.setArt(b: Bitmap?, emptyPadDp: Int) {
    if (b != null) {
        if (tag !== b) {
            setImageBitmap(b)
            imageTintList = null
            background = null
            setPadding(0, 0, 0, 0)
            scaleType = ImageView.ScaleType.CENTER_CROP
            tag = b
        }
    } else if (tag !== NO_ART) {
        setImageResource(R.drawable.ic_music)
        imageTintList = ColorStateList.valueOf(Palette.SECONDARY)
        background = ColorDrawable(Palette.SURFACE)
        val p = dpi(emptyPadDp)
        setPadding(p, p, p, p)
        scaleType = ImageView.ScaleType.FIT_CENTER
        tag = NO_ART
    }
}

internal fun ImageView.setAvatar(d: Drawable?, emptyPadDp: Int = 10) {
    tag = null
    if (d != null) {
        setImageDrawable(d)
        imageTintList = null
        background = null
        setPadding(0, 0, 0, 0)
        scaleType = ImageView.ScaleType.CENTER_CROP
    } else {
        setImageResource(R.drawable.ic_person)
        imageTintList = ColorStateList.valueOf(Palette.SECONDARY)
        background = ColorDrawable(Palette.SURFACE)
        val p = dpi(emptyPadDp)
        setPadding(p, p, p, p)
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
}

/** Picks a bright, saturated colour from album art for the equalizer and progress bar. */
internal fun accentColor(bitmap: Bitmap?): Int {
    if (bitmap == null) return Palette.WHITE
    return try {
        val src = if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap
        val small = Bitmap.createScaledBitmap(src, 12, 12, true)
        val hsv = FloatArray(3)
        var best = Palette.WHITE
        var bestScore = -1f
        for (x in 0 until small.width) for (y in 0 until small.height) {
            val c = small.getPixel(x, y)
            Color.colorToHSV(c, hsv)
            if (hsv[2] < 0.3f) continue
            val score = hsv[1] * 0.7f + hsv[2] * 0.3f
            if (score > bestScore) { bestScore = score; best = c }
        }
        Color.colorToHSV(best, hsv)
        if (hsv[1] < 0.15f) return Palette.WHITE
        hsv[1] = min(hsv[1], 0.8f)
        hsv[2] = max(hsv[2], 0.9f)
        Color.HSVToColor(hsv)
    } catch (e: Exception) {
        Palette.WHITE
    }
}

internal fun formatTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
    else "%d:%02d".format(s / 60, s % 60)
}
