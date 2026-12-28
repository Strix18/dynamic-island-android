package dev.island

import android.app.PendingIntent
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Chronometer
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * An ongoing "live" notification: food/grocery delivery, rides, navigation, timers, recordings,
 * downloads, and anything Android 16+ promotes to a Live Update.
 */
internal data class LiveInfo(
    val key: String,
    val pkg: String,
    val title: String,
    val text: String,
    val appIcon: Drawable?,
    val largeIcon: Drawable?,
    val contentIntent: PendingIntent?,
    /** Few characters for the pill: "12 min", "8:45 PM", "65%". */
    val shortText: String?,
    /** Wall-clock time a timer counts from/to, if the notification shows one. */
    val chronoWhen: Long?,
    val countDown: Boolean,
    val progress: Int,
    val max: Int,
    val indeterminate: Boolean,
    val accent: Int,
    val updated: Long,
) {
    val hasProgress get() = indeterminate || max > 0
    val fraction get() = if (max > 0) (progress.toFloat() / max).coerceIn(0f, 1f) else 0f
    val chronoBase: Long get() = SystemClock.elapsedRealtime() - (System.currentTimeMillis() - (chronoWhen ?: 0L))
}

private fun Context.liveChrono(sp: Float, color: Int) = Chronometer(this).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    setTextColor(color)
    typeface = Typeface.create(Typeface.DEFAULT, 600, false)
    fontFeatureSettings = "tnum"
    includeFontPadding = false
}

/** Thin progress bar; slides a segment back and forth when indeterminate. */
internal class LiveBarView(ctx: Context) : View(ctx) {
    var color = Palette.WHITE
    private var fraction = 0f
    private var indeterminate = false
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.TRACK }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    fun set(f: Float, indet: Boolean, c: Int) {
        fraction = f; indeterminate = indet; color = c
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val h = height.toFloat()
        val rad = h / 2f
        r.set(0f, 0f, width.toFloat(), h)
        c.drawRoundRect(r, rad, rad, track)
        fill.color = color
        if (indeterminate) {
            val t = (SystemClock.uptimeMillis() % 1600L) / 1600f
            val seg = width * 0.3f
            val x = (width + seg) * t - seg
            r.set(x.coerceAtLeast(0f), 0f, (x + seg).coerceAtMost(width.toFloat()), h)
            if (r.width() > 0) c.drawRoundRect(r, rad, rad, fill)
            if (isShown) postInvalidateOnAnimation()
        } else if (fraction > 0f) {
            r.set(0f, 0f, (width * fraction).coerceAtLeast(h), h)
            c.drawRoundRect(r, rad, rad, fill)
        }
    }
}

/** Small ring for the compact pill when there is progress but no short text. */
internal class LiveRingView(ctx: Context) : View(ctx) {
    private var fraction = 0f
    private var indeterminate = false
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Palette.TRACK }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val r = RectF()

    fun set(f: Float, indet: Boolean, c: Int) {
        fraction = f; indeterminate = indet; fill.color = c
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val sw = dp(2.6f)
        track.strokeWidth = sw; fill.strokeWidth = sw
        r.set(sw / 2, sw / 2, width - sw / 2, height - sw / 2)
        c.drawOval(r, track)
        if (indeterminate) {
            val start = (SystemClock.uptimeMillis() % 1000L) * 0.36f
            c.drawArc(r, start, 90f, false, fill)
            if (isShown) postInvalidateOnAnimation()
        } else {
            c.drawArc(r, -90f, 360f * fraction, false, fill)
        }
    }
}

internal class CompactLiveView(ctx: Context) : FrameLayout(ctx) {
    private val icon = ImageView(ctx).apply { roundCorners(null) }
    private val text = ctx.label(13f, Palette.WHITE, 600).apply { fontFeatureSettings = "tnum" }
    private val chrono = ctx.liveChrono(13f, Palette.WHITE)
    private val ring = LiveRingView(ctx)

    init {
        addView(icon, LayoutParams(0, 0, Gravity.START or Gravity.CENTER_VERTICAL))
        addView(text, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dpi(14) })
        addView(chrono, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dpi(14) })
        addView(ring, LayoutParams(dpi(18), dpi(18), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dpi(12) })
    }

    /** Width the right-hand side needs, so the controller can size the pill. */
    fun rightWidth(l: LiveInfo): Float = when {
        l.shortText != null -> text.paint.measureText(l.shortText) + dp(14)
        l.chronoWhen != null -> chrono.paint.measureText("00:00") + dp(14)
        else -> dp(30)
    }

    fun bind(l: LiveInfo, pillH: Int) {
        val size = pillH - dpi(12)
        val lp = icon.layoutParams as LayoutParams
        if (lp.width != size) {
            lp.width = size; lp.height = size; lp.marginStart = dpi(7)
            icon.layoutParams = lp
        }
        icon.setAvatar(l.appIcon, 3)
        text.visibility = View.GONE
        chrono.visibility = View.GONE
        ring.visibility = View.GONE
        when {
            l.shortText != null -> {
                text.visibility = View.VISIBLE
                text.text = l.shortText
                text.setTextColor(l.accent)
                chrono.stop()
            }
            l.chronoWhen != null -> {
                chrono.visibility = View.VISIBLE
                chrono.isCountDown = l.countDown
                chrono.base = l.chronoBase
                chrono.setTextColor(l.accent)
                chrono.start()
            }
            else -> {
                ring.visibility = View.VISIBLE
                ring.set(l.fraction, l.indeterminate || !l.hasProgress, l.accent)
                chrono.stop()
            }
        }
    }
}

internal class LiveExpandedView(ctx: Context) : LinearLayout(ctx) {
    private val avatar = ImageView(ctx).apply { roundCorners(null) }
    private val badge = ImageView(ctx).apply {
        background = oval(0xFF000000.toInt())
        val p = dpi(2)
        setPadding(p, p, p, p)
    }
    private val title = ctx.label(15f, Palette.WHITE, 600)
    private val body = ctx.label(14f, Palette.SECONDARY, 400, 2)
    private val big: TextView = ctx.label(17f, Palette.WHITE, 700).apply { fontFeatureSettings = "tnum" }
    private val chrono = ctx.liveChrono(17f, Palette.WHITE)
    private val bar = LiveBarView(ctx)

    init {
        orientation = VERTICAL
        val row = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val box = FrameLayout(ctx).apply {
                addView(avatar, FrameLayout.LayoutParams(dpi(46), dpi(46)))
                addView(badge, FrameLayout.LayoutParams(dpi(21), dpi(21), Gravity.BOTTOM or Gravity.END))
            }
            addView(box, LayoutParams(dpi(50), dpi(50)))
            val col = LinearLayout(ctx).apply {
                orientation = VERTICAL
                addView(title)
                addView(body, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dpi(3) })
            }
            addView(col, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dpi(12); marginEnd = dpi(10) })
            addView(big)
            addView(chrono)
        }
        addView(row, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(bar, LayoutParams(MATCH_PARENT, dpi(5)).apply { topMargin = dpi(12); marginStart = dpi(2); marginEnd = dpi(2) })
    }

    fun bind(l: LiveInfo, inset: Int) {
        setPadding(dpi(16), inset, dpi(20), dpi(14))
        title.text = l.title
        body.text = l.text
        body.visibility = if (l.text.isBlank()) View.GONE else View.VISIBLE
        avatar.setAvatar(l.largeIcon ?: l.appIcon)
        if (l.largeIcon != null && l.appIcon != null) {
            badge.visibility = View.VISIBLE
            badge.setImageDrawable(l.appIcon)
        } else badge.visibility = View.GONE

        big.visibility = View.GONE
        chrono.visibility = View.GONE
        if (l.shortText != null) {
            big.visibility = View.VISIBLE
            big.text = l.shortText
            big.setTextColor(l.accent)
            chrono.stop()
        } else if (l.chronoWhen != null) {
            chrono.visibility = View.VISIBLE
            chrono.isCountDown = l.countDown
            chrono.base = l.chronoBase
            chrono.setTextColor(l.accent)
            chrono.start()
        } else chrono.stop()

        bar.visibility = if (l.hasProgress) View.VISIBLE else View.GONE
        bar.set(l.fraction, l.indeterminate, l.accent)
    }

    companion object {
        fun heightDp(l: LiveInfo) = if (l.hasProgress) 83 else 66
    }
}
