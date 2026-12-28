package dev.island

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The black pill. It morphs between rectangles (in screen coordinates) with a spring, clips its
 * content to the rounded shape and cross-fades between content views.
 *
 * The overlay window only covers the pill (plus room for the spring overshoot while animating), so
 * touches everywhere else go to the apps underneath.
 */
internal class IslandView(context: Context) : FrameLayout(context) {

    interface Host {
        fun onWindowRect(r: Rect)
        fun onTap()
        fun onLongPress()
        fun onSwipe(down: Boolean)
        fun onOutside()
        fun onTouched()
    }

    var host: Host? = null
    private var originX = 0
    private var originY = 0

    private val cur = RectF()
    private val from = RectF()
    private val to = RectF()
    private var curR = 0f
    private var fromR = 0f
    private var toR = 0f

    private var current: View? = null
    private var contentChanged = false
    private val leaving = ArrayList<View>()
    private var settled: (() -> Unit)? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val path = Path()
    private val local = RectF()

    // iOS-like: growing is soft with a visible bounce; shrinking is a little quicker, still springy.
    private val growSpring = SpringForce(1f).setDampingRatio(0.66f).setStiffness(200f)
    private val shrinkSpring = SpringForce(1f).setDampingRatio(0.76f).setStiffness(290f)
    // App -> island: slow enough to follow with your eye (~0.6 s), then a "gulp".
    private val absorbSpring = SpringForce(1f).setDampingRatio(0.84f).setStiffness(88f)
    private val blurMax = dp(14)

    /** Black shape opacity (only the app-into-island animation fades it in). */
    private var shapeAlpha = 1f
    private var absorbPending = false
    private var absorbing = false
    private var bumped = false

    /**
     * The "gulp": after something lands in the pill it swells a little wider and taller, then
     * springs back. 0 = at rest; drawn as an inflation of the pill.
     */
    private val bumpValue = FloatValueHolder(0f)
    private val bump = SpringAnimation(bumpValue).apply {
        spring = SpringForce(0f).setDampingRatio(0.42f).setStiffness(230f)
        setMinimumVisibleChange(0.002f)
        addUpdateListener { _, _, _ -> invalidate() }
    }

    fun kickBump(strength: Float) {
        bump.cancel()
        bump.setStartValue(bumpValue.value)
        bump.setStartVelocity(strength * 9f)
        bump.start()
    }

    /** Spring to use for the next morph only (the app-into-island animation). */
    var oneShotSpring: SpringForce? = null

    /** The pill's current bounds in this view's coordinates. */
    fun pillInView(): Rect {
        val r = Rect()
        cur.roundOut(r)
        r.offset(-originX, -originY)
        return r
    }

    /** True when the window is pinned at the screen's top-left and only its height changes. */
    var fixedOrigin = false

    private val anim = SpringAnimation(FloatValueHolder(1f)).apply {
        spring = growSpring
        setMinimumVisibleChange(0.0005f)
        addUpdateListener { _, v, _ -> applyProgress(v) }
        addEndListener { _, canceled, _, _ -> if (!canceled) finish() }
    }

    private val swipeSlop = dp(22)
    private var downY = 0f
    private var swiped = false
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean { host?.onTap(); return true }
        override fun onLongPress(e: MotionEvent) { host?.onLongPress() }
    })

    fun setOrigin(x: Int, y: Int) {
        originX = x
        originY = y
        placeChildren()
        invalidate()
    }

    /** Snap to a shape without animating (used once at start-up). */
    fun jumpTo(r: RectF, radius: Float) {
        anim.cancel()
        from.set(r); to.set(r); cur.set(r)
        fromR = radius; toR = radius; curR = radius
        host?.onWindowRect(windowFor(r, r, settled = true))
        invalidate()
    }

    /** Morph to [target]. Returns false if that is already where we are headed. */
    fun show(content: View?, target: RectF, radius: Float, animate: Boolean, onSettled: (() -> Unit)? = null): Boolean {
        if (content === current && target == to && radius == toR) return false
        val w = target.width().roundToInt()
        val h = target.height().roundToInt()

        anim.cancel()
        removeCallbacks(startNow)
        neededHeight = 0
        from.set(cur); fromR = curR
        to.set(target); toR = radius
        settled = onSettled

        contentChanged = content !== current
        if (contentChanged) {
            current?.let { if (!leaving.contains(it)) leaving.add(it) }
            current = content
        }
        content?.let { c ->
            leaving.remove(c)
            val lp = c.layoutParams
            if (c.parent == null) {
                addView(c, LayoutParams(w, h))
            } else if (lp.width != w || lp.height != h) {
                lp.width = w; lp.height = h
                c.layoutParams = lp
            }
        }
        val win = windowFor(from, to, settled = false)
        host?.onWindowRect(win)

        updateTouchRegion()
        if (animate && !from.isEmpty) {
            val grow = to.width() * to.height() >= from.width() * from.height()
            absorbing = absorbPending
            absorbPending = false
            bumped = false
            anim.spring = when {
                absorbing -> absorbSpring
                oneShotSpring != null -> oneShotSpring!!
                grow -> growSpring
                else -> shrinkSpring
            }
            oneShotSpring = null
            anim.setStartValue(0f)
            applyProgress(0f)
            // Don't start until the window has actually grown, or the first part of the morph
            // is clipped and the shape seems to jump.
            startWhenFits(win.bottom - originY)
        } else {
            finish()
        }
        return true
    }

    /**
     * Start the app-into-island animation: sit invisibly on [card] with [content] (the app icon),
     * then the next [show] fades the shape in while springing it into the pill.
     */
    fun prepareAbsorb(card: RectF, radius: Float, content: View) {
        anim.cancel()
        show(content, card, radius, animate = false)
        shapeAlpha = 0f
        content.alpha = 0f
        absorbPending = true
        invalidate()
    }

    private var neededHeight = 0
    private val startNow = Runnable { if (neededHeight > 0) { neededHeight = 0; anim.start() } }

    private fun startWhenFits(h: Int) {
        removeCallbacks(startNow)
        if (height >= h || !isAttachedToWindow) {
            neededHeight = 0
            anim.start()
        } else {
            neededHeight = h
            postDelayed(startNow, 80) // never wait longer than a few frames
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (neededHeight > 0 && h >= neededHeight) {
            removeCallbacks(startNow)
            neededHeight = 0
            // Start on the next frame so the first drawn frame is already the new size.
            postOnAnimation { anim.start() }
        }
    }

    private fun windowFor(a: RectF, b: RectF, settled: Boolean): Rect {
        val u = RectF(a).apply { union(b) }
        val screenW = resources.displayMetrics.widthPixels.toFloat()
        // Settled windows keep a little room for the gulp bounce.
        val mx = if (settled) dp(16) else dp(16) + abs(a.width() - b.width()) * 0.12f
        val my = if (settled) dp(7) else dp(10) + abs(a.height() - b.height()) * 0.12f
        return Rect(
            floor(max(0f, u.left - mx)).toInt(),
            floor(max(0f, u.top - if (settled) 0f else dp(2))).toInt(),
            ceil(min(screenW, u.right + mx)).toInt(),
            ceil(u.bottom + my).toInt(),
        )
    }

    private fun applyProgress(p: Float) {
        cur.set(
            lerp(from.left, to.left, p), lerp(from.top, to.top, p),
            lerp(from.right, to.right, p), lerp(from.bottom, to.bottom, p),
        )
        curR = min(lerp(fromR, toR, p), min(cur.width(), cur.height()) / 2f).coerceAtLeast(0f)
        if (absorbing) {
            shapeAlpha = clamp01(p / 0.1f)
            if (!bumped && p >= 0.9f) { bumped = true; kickBump(1.8f) }
        }
        current?.let {
            if (absorbing) {
                // The pill's own content appears once the app has nearly arrived.
                val a = clamp01((p - 0.6f) / 0.3f)
                it.alpha = a
                it.scaleX = 1f; it.scaleY = 1f
                blur(it, (1f - a) * blurMax * 0.6f)
            } else if (contentChanged) {
                // Content arrives once the shape has room for it: fade, sharpen and settle in.
                val a = clamp01((p - 0.18f) / 0.5f)
                it.alpha = a
                val s = lerp(0.88f, 1f, clamp01(p))
                it.scaleX = s; it.scaleY = s
                blur(it, (1f - a) * blurMax)
            } else {
                it.alpha = 1f; it.scaleX = 1f; it.scaleY = 1f
                blur(it, 0f)
            }
        }
        for (v in leaving) {
            if (absorbing) {
                // App icon rides up with the card and fades as it reaches the pill.
                val out = clamp01((p - 0.25f) / 0.4f)
                v.alpha = shapeAlpha * (1f - out)
                val s = lerp(1f, 0.35f, clamp01(p))
                v.scaleX = s; v.scaleY = s
                blur(v, 0f)
                continue
            }
            val out = clamp01(p / 0.28f)
            v.alpha = 1f - out
            val s = lerp(1f, 0.92f, out)
            v.scaleX = s; v.scaleY = s
            blur(v, out * blurMax)
        }
        placeChildren()
        invalidate()
    }

    private fun finish() {
        applyProgress(1f)
        if (absorbing && !bumped) { bumped = true; kickBump(1.8f) }
        absorbing = false
        shapeAlpha = 1f
        current?.let { it.alpha = 1f; it.scaleX = 1f; it.scaleY = 1f; blur(it, 0f) }
        for (v in leaving) { blur(v, 0f); removeView(v) }
        leaving.clear()
        host?.onWindowRect(windowFor(to, to, settled = true))
        updateTouchRegion()
        val cb = settled
        settled = null
        cb?.invoke()
    }

    private val blurOf = HashMap<View, Int>()

    private fun blur(v: View, radius: Float) {
        // Blurring big views every frame is expensive; only small pill content gets it.
        val r = if (v.height > dp(320)) 0f else (radius * 2).toInt() / 2f // half-pixel steps
        val key = (r * 2).toInt()
        if (blurOf[v] == key) return
        blurOf[v] = key
        v.setRenderEffect(if (r < 0.75f) null else RenderEffect.createBlurEffect(r, r, Shader.TileMode.DECAL))
    }

    /** With a pinned window, only the pill itself takes touches; everything else falls through. */
    private fun updateTouchRegion() {
        if (!fixedOrigin || Build.VERSION.SDK_INT < 34) return
        val sc = rootSurfaceControl ?: return
        val r = Rect()
        to.roundOut(r)
        sc.setTouchableRegion(Region(r))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateTouchRegion()
    }

    private fun placeChildren() {
        val cx = cur.centerX() - originX
        val cy = cur.centerY() - originY
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            c.translationX = cx - (c.left + c.width / 2f)
            c.translationY = cy - (c.top + c.height / 2f)
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        placeChildren()
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (cur.isEmpty) return
        local.set(cur)
        local.offset(-originX.toFloat(), -originY.toFloat())
        // Gulp: swell wider and a touch taller (or squeeze slightly on the rebound).
        val b = bumpValue.value.coerceIn(-0.6f, 1.4f)
        local.inset(-b * dp(11), -b * dp(3.5f))
        val r = (curR + b * dp(3.5f)).coerceAtLeast(0f)
        path.rewind()
        path.addRoundRect(local, r, r, Path.Direction.CW)
        paint.alpha = (shapeAlpha * 255).toInt()
        canvas.drawPath(path, paint)
        val save = canvas.save()
        canvas.clipPath(path)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            host?.onOutside()
            return false
        }
        host?.onTouched()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downY = ev.rawY; swiped = false; childOwnsTouch = false }
            MotionEvent.ACTION_MOVE -> if (!swiped && !childOwnsTouch) {
                val dy = ev.rawY - downY
                if (abs(dy) > swipeSlop) {
                    swiped = true
                    val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel)
                    gestures.onTouchEvent(cancel)
                    cancel.recycle()
                    host?.onSwipe(down = dy > 0)
                    return true
                }
            }
        }
        if (swiped) return true
        return super.dispatchTouchEvent(ev)
    }

    /** Set when a child (the music scrubber) claims the gesture, so a drag isn't read as a swipe. */
    private var childOwnsTouch = false

    override fun requestDisallowInterceptTouchEvent(disallow: Boolean) {
        super.requestDisallowInterceptTouchEvent(disallow)
        if (disallow) childOwnsTouch = true
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        gestures.onTouchEvent(ev)
        return true
    }
}
