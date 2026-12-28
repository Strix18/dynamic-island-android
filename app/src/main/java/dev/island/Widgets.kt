package dev.island

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

/** Little bouncing bars shown next to the album art while music plays. */
internal class EqualizerView(ctx: Context) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette.WHITE }
    private val phases = floatArrayOf(0f, 1.7f, 3.1f, 4.6f)
    private val speeds = floatArrayOf(5.1f, 6.7f, 4.3f, 7.9f)

    var color: Int = Palette.WHITE
        set(v) { if (field != v) { field = v; paint.color = v; invalidate() } }
    var playing = false
        set(v) { if (field != v) { field = v; invalidate() } }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); invalidate() }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) invalidate()
    }

    override fun onDraw(c: Canvas) {
        val bars = phases.size
        val t = SystemClock.uptimeMillis() / 1000f
        val gap = dp(2.5f)
        val bw = (width - gap * (bars - 1)) / bars
        for (i in 0 until bars) {
            val amp = if (playing) {
                0.25f + 0.75f * abs(sin(t * speeds[i] + phases[i])) * (0.55f + 0.45f * abs(sin(t * 1.3f + i)))
            } else 0.2f
            val h = max(bw, height * amp)
            val x = i * (bw + gap)
            val top = (height - h) / 2f
            c.drawRoundRect(x, top, x + bw, top + h, bw / 2f, bw / 2f, paint)
        }
        if (playing && isShown) postInvalidateOnAnimation()
    }
}

/** Battery glyph with fill level. */
internal class BatteryView(ctx: Context) : View(ctx) {
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.3f)
        color = 0x80FFFFFF.toInt()
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private var level = 100
    private var charging = false

    fun set(level: Int, charging: Boolean) {
        this.level = level.coerceIn(0, 100)
        this.charging = charging
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val nub = dp(2.2f)
        val sw = outline.strokeWidth
        val r = dp(3.5f)
        val bodyR = width - nub - dp(0.8f)
        outline.color = if (charging) 0xB330D158.toInt() else 0x80FFFFFF.toInt()
        c.drawRoundRect(sw / 2, sw / 2, bodyR - sw / 2, height - sw / 2, r, r, outline)
        val inset = dp(2.2f)
        fill.color = when {
            charging -> Palette.GREEN
            level <= 20 -> Palette.RED
            else -> Palette.WHITE
        }
        val w = (bodyR - inset * 2) * level / 100f
        c.drawRoundRect(inset, inset, inset + w, height - inset, r - inset / 2, r - inset / 2, fill)
        fill.color = if (charging) Palette.GREEN else 0x80FFFFFF.toInt()
        c.drawRoundRect(width - nub, height * 0.32f, width.toFloat(), height * 0.68f, nub / 2, nub / 2, fill)
        if (charging) {
            // Bolt cut out of the middle of the battery, like iOS.
            val cx = bodyR / 2f
            val h = height.toFloat()
            bolt.rewind()
            bolt.moveTo(cx + h * 0.10f, h * 0.10f)
            bolt.lineTo(cx - h * 0.24f, h * 0.56f)
            bolt.lineTo(cx - h * 0.01f, h * 0.56f)
            bolt.lineTo(cx - h * 0.10f, h * 0.90f)
            bolt.lineTo(cx + h * 0.24f, h * 0.44f)
            bolt.lineTo(cx + h * 0.01f, h * 0.44f)
            bolt.close()
            // White where the battery is empty, black where it is filled.
            boltPaint.color = Palette.WHITE
            c.drawPath(bolt, boltPaint)
            val save = c.save()
            c.clipRect(inset, 0f, inset + w, h)
            boltPaint.color = 0xFF000000.toInt()
            c.drawPath(bolt, boltPaint)
            c.restoreToCount(save)
        }
    }

    private val bolt = android.graphics.Path()
    private val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt() }
}

