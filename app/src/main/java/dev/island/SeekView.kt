package dev.island

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.PathInterpolator
import kotlin.math.abs

/**
 * iOS-style scrubber: elapsed time, bar, remaining time.
 *
 * - Drag anywhere on it: the playhead moves with your finger (relative, so it never jumps).
 * - A quick tap jumps to that spot.
 * - While held, the bar grows and the times brighten.
 * - After letting go it stays where you dropped it until the player catches up.
 */
internal class SeekView(ctx: Context) : View(ctx) {
    var accent = Palette.WHITE
        set(v) { field = v; invalidate() }
    var canSeek = false
        set(v) { field = v; invalidate() }
    var onSeek: (Long) -> Unit = {}

    private var pos = 0L
    private var dur = 0L

    private var dragging = false
    private var moved = false
    private var dragFrac = 0f
    private var startFrac = 0f
    private var downX = 0f
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop

    /** Where we last seeked to, and until when to trust it over the player's position. */
    private var pendingFrac = -1f
    private var pendingUntil = 0L

    /** 0 = resting, 1 = grabbed. Animated. */
    private var grab = 0f
    private var grabAnim: ValueAnimator? = null
    private val ease = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)

    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
        typeface = Typeface.create(Typeface.DEFAULT, 500, false)
        fontFeatureSettings = "tnum"
    }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    fun set(position: Long, duration: Long) {
        pos = position
        dur = duration
        if (pendingFrac >= 0 && duration > 0) {
            val near = abs(position.toFloat() / duration - pendingFrac) * duration < 2500
            if (near || SystemClock.uptimeMillis() > pendingUntil) pendingFrac = -1f
        }
        invalidate()
    }

    private fun labelWidth() = text.measureText(if (dur >= 3_600_000) "-0:00:00" else "-00:00") + dp(12)
    private fun trackWidth() = (width - 2 * labelWidth()).coerceAtLeast(1f)

    private fun shownFrac(): Float = when {
        dragging -> dragFrac
        pendingFrac >= 0 -> pendingFrac
        dur > 0 -> (pos.toFloat() / dur).coerceIn(0f, 1f)
        else -> 0f
    }

    override fun onDraw(c: Canvas) {
        if (dur <= 0) return
        val frac = shownFrac()
        val cur = (frac * dur).toLong()
        val cy = height / 2f
        val g = grab

        text.color = blend(Palette.SECONDARY, Palette.WHITE, g)
        val baseline = cy - (text.descent() + text.ascent()) / 2
        text.textAlign = Paint.Align.LEFT
        c.drawText(formatTime(cur), 0f, baseline, text)
        text.textAlign = Paint.Align.RIGHT
        c.drawText("-" + formatTime(dur - cur), width.toFloat(), baseline, text)

        val tw = labelWidth()
        val l = tw
        val r = width - tw
        // Grows from 6dp to 11dp and stretches a touch wider while held, like iOS.
        val h = lerp(dp(6), dp(11), g)
        val stretch = dp(4) * g
        val left = l - stretch
        val right = r + stretch
        track.color = blend(Palette.TRACK, 0x55FFFFFF, g)
        c.drawRoundRect(left, cy - h / 2, right, cy + h / 2, h / 2, h / 2, track)
        fill.color = if (canSeek) blend(accent, Palette.WHITE, g * 0.6f) else Palette.SECONDARY
        val fx = left + (right - left) * frac
        if (fx > left) c.drawRoundRect(left, cy - h / 2, fx.coerceAtLeast(left + h), cy + h / 2, h / 2, h / 2, fill)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!canSeek || dur <= 0) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = true
                moved = false
                downX = e.x
                startFrac = shownFrac()
                dragFrac = startFrac
                animateGrab(1f)
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - downX
                if (!moved && abs(dx) > slop) moved = true
                if (moved) {
                    val before = dragFrac
                    dragFrac = (startFrac + dx / trackWidth()).coerceIn(0f, 1f)
                    // Bump at both ends, like the iOS scrubber.
                    if ((dragFrac == 0f || dragFrac == 1f) && before != dragFrac) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!moved) {
                    // A tap jumps to the tapped spot.
                    dragFrac = ((e.x - labelWidth()) / trackWidth()).coerceIn(0f, 1f)
                }
                dragging = false
                pendingFrac = dragFrac
                pendingUntil = SystemClock.uptimeMillis() + 2000
                pos = (dragFrac * dur).toLong()
                onSeek(pos)
                animateGrab(0f)
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                animateGrab(0f)
            }
        }
        invalidate()
        return true
    }

    private fun animateGrab(to: Float) {
        grabAnim?.cancel()
        grabAnim = ValueAnimator.ofFloat(grab, to).apply {
            duration = if (to > grab) 180 else 260
            interpolator = ease
            addUpdateListener { grab = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        val u = t.coerceIn(0f, 1f)
        fun ch(s: Int) = ((a shr s and 0xFF) + ((b shr s and 0xFF) - (a shr s and 0xFF)) * u).toInt() shl s
        return ch(24) or ch(16) or ch(8) or ch(0)
    }
}
