package dev.island

import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** App icon as an iOS-style rounded square (Pixel icons are circles by default). */
internal fun iosIcon(d: Drawable?, size: Int): Drawable? {
    d ?: return null
    if (size <= 0) return d
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    val r = size * 0.225f
    val clip = Path().apply { addRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), r, r, Path.Direction.CW) }
    c.clipPath(clip)
    if (d is AdaptiveIconDrawable) {
        // Layers are 108 units with the visible icon in the middle 72: draw them 1.5x and centre.
        val o = size / 4
        d.background?.let { it.setBounds(-o, -o, size + o, size + o); it.draw(c) }
        d.foreground?.let { it.setBounds(-o, -o, size + o, size + o); it.draw(c) }
    } else {
        d.setBounds(0, 0, size, size)
        d.draw(c)
    }
    return BitmapDrawable(null, bmp)
}

/** The content of an iOS notification banner. */
internal class BannerView(ctx: Context) : LinearLayout(ctx) {
    private val iconBox = FrameLayout(ctx)
    private val icon = ImageView(ctx)
    private val badge = ImageView(ctx)
    val title: TextView = ctx.label(15f, Palette.WHITE, 600)
    private val time = ctx.label(13f, Palette.SECONDARY).apply { text = "now" }
    val body: TextView = ctx.label(15f, Palette.WHITE, 400, 4)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dpi(14), dpi(12), dpi(16), dpi(12))
        iconBox.addView(icon, FrameLayout.LayoutParams(dpi(38), dpi(38), Gravity.CENTER))
        iconBox.addView(badge, FrameLayout.LayoutParams(dpi(17), dpi(17), Gravity.BOTTOM or Gravity.END).apply {
            marginEnd = -dpi(2); bottomMargin = -dpi(2)
        })
        iconBox.clipChildren = false
        addView(iconBox, LayoutParams(dpi(40), dpi(40)).apply { gravity = Gravity.TOP; topMargin = dpi(1) })
        val head = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LayoutParams(0, WRAP_CONTENT, 1f))
            addView(time, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dpi(8) })
        }
        val col = LinearLayout(ctx).apply {
            orientation = VERTICAL
            addView(head, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(body, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dpi(1) })
        }
        addView(col, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dpi(10) })
        body.setLineSpacing(0f, 1.08f)
    }

    fun bind(n: NotifInfo, dark: Boolean) {
        val fg = if (dark) Palette.WHITE else 0xFF000000.toInt()
        title.setTextColor(fg)
        body.setTextColor(if (dark) 0xF2FFFFFF.toInt() else 0xF2000000.toInt())
        time.setTextColor(if (dark) 0x99EBEBF5.toInt() else 0x993C3C43.toInt())
        title.text = n.title
        body.text = n.text
        body.visibility = if (n.text.isBlank()) View.GONE else View.VISIBLE
        body.maxLines = 4
        val s = dpi(38)
        if (n.avatar != null) {
            // Messages from people: round photo with the app icon tucked in the corner (iOS 15+).
            icon.setImageDrawable(n.avatar)
            icon.scaleType = ImageView.ScaleType.CENTER_CROP
            icon.roundCorners(null)
            badge.visibility = if (n.appIcon != null) View.VISIBLE else View.GONE
            badge.setImageDrawable(iosIcon(n.appIcon, dpi(17)))
        } else {
            icon.setImageDrawable(iosIcon(n.appIcon, s))
            icon.scaleType = ImageView.ScaleType.FIT_CENTER
            icon.outlineProvider = ViewOutlineProvider.BACKGROUND
            icon.clipToOutline = false
            badge.visibility = View.GONE
        }
    }

    fun expandBody() { body.maxLines = 12 }
}

/**
 * iOS notification banner: a frosted, rounded card that drops in from the top, follows your finger,
 * flicks away upwards and expands when pulled down.
 */
internal class Banner(private val base: Context, private val token: () -> IBinder?) {
    var onTap: (NotifInfo) -> Unit = {}

    private val ctx = ContextThemeWrapper(base, R.style.Theme_Island_Banner)
    private val handler = Handler(Looper.getMainLooper())
    private val wm = base.getSystemService(WindowManager::class.java)
    private var dialog: Dialog? = null
    private var info: NotifInfo? = null
    private var baseY = 0
    private var heightPx = 0
    private var hideMs = 5000L
    private var leaving = false

    /** Vertical offset from the resting position, in px. Negative = above. */
    private val offset = FloatValueHolder(0f)
    private val spring = SpringAnimation(offset).apply {
        spring = SpringForce(0f).setDampingRatio(0.82f).setStiffness(340f)
        setMinimumVisibleChange(0.5f)
        addUpdateListener { _, v, _ -> place(v) }
        addEndListener { _, canceled, _, _ -> if (!canceled && leaving) remove() }
    }
    private val autoHide = Runnable { hide() }

    val showingKey: String? get() = if (dialog != null && !leaving) info?.key else null

    private val content = BannerView(ctx)
    private val root = object : FrameLayout(ctx) {
        private var downY = 0f
        private var dragging = false
        private var vt: VelocityTracker? = null
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop

        override fun onInterceptTouchEvent(ev: MotionEvent) = true

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    handler.removeCallbacks(autoHide)
                    spring.cancel()
                    downY = e.rawY - offset.value
                    dragging = false
                    vt = VelocityTracker.obtain()
                    vt?.addMovement(e)
                    content.animate().scaleX(0.985f).scaleY(0.985f).setDuration(120).start()
                }
                MotionEvent.ACTION_MOVE -> {
                    vt?.addMovement(e)
                    val dy = e.rawY - downY
                    if (!dragging && abs(dy - offset.value) > slop) dragging = true
                    if (dragging) {
                        // Free upwards; rubber-band downwards, and pulling down far shows more text.
                        val v = if (dy <= 0) dy else dp(40) * (1f - 1f / (dy / dp(120) + 1f))
                        offset.value = v
                        place(v)
                        if (dy > dp(70)) content.expandBody()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    vt?.addMovement(e)
                    vt?.computeCurrentVelocity(1000)
                    val vy = vt?.yVelocity ?: 0f
                    vt?.recycle(); vt = null
                    content.animate().scaleX(1f).scaleY(1f).setDuration(180).start()
                    if (!dragging && e.actionMasked == MotionEvent.ACTION_UP) {
                        info?.let { onTap(it) }
                        hide()
                    } else if (offset.value < -heightPx * 0.3f || vy < -900) {
                        hide(vy)
                    } else {
                        settle(0f, vy)
                        handler.postDelayed(autoHide, hideMs)
                    }
                }
            }
            return true
        }
    }.apply {
        addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun dark() = (base.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** Show [n], resting with its top edge at [topPx]. */
    fun show(n: NotifInfo, topPx: Int, seconds: Int) {
        info = n
        baseY = topPx
        hideMs = max(4000L, seconds * 1000L + 1000L)
        val dark = true
        content.bind(n, dark)
        handler.removeCallbacks(autoHide)
        handler.postDelayed(autoHide, hideMs)

        val screenW = wm.maximumWindowMetrics.bounds.width()
        val width = min(screenW - ctx.dpi(16), ctx.dpi(560))
        content.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        heightPx = content.measuredHeight

        val d = dialog
        if (d != null && !leaving) {
            // Already on screen: swap the content with a little nudge.
            applyBackground(d.window!!, dark)
            content.scaleX = 0.96f; content.scaleY = 0.96f
            content.animate().scaleX(1f).scaleY(1f).setDuration(260)
                .setInterpolator(android.view.animation.OvershootInterpolator(2f)).start()
            return
        }
        spring.cancel()
        leaving = false
        remove()
        val tok = token() ?: return
        val dlg = Dialog(ctx, R.style.Theme_Island_Banner)
        val w = dlg.window ?: return
        w.requestFeature(Window.FEATURE_NO_TITLE)
        (root.parent as? android.view.ViewGroup)?.removeView(root)
        dlg.setContentView(root)
        w.setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        w.setFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_DIM_BEHIND,
        )
        w.setFormat(android.graphics.PixelFormat.TRANSLUCENT)
        applyBackground(w, dark)
        w.setWindowAnimations(0)
        val lp = w.attributes
        lp.token = tok
        lp.width = width
        lp.height = WRAP_CONTENT
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        lp.fitInsetsTypes = 0
        lp.title = "Island banner"
        val start = -(baseY + heightPx + ctx.dp(20))
        offset.value = start
        lp.y = (baseY + start).roundToInt()
        w.attributes = lp
        dlg.setCanceledOnTouchOutside(false)
        try {
            dlg.show()
        } catch (_: Exception) {
            return
        }
        dialog = dlg
        // The blur needs the window attached; apply it again now that it is.
        applyBackground(w, dark)
        settle(0f, 0f)
    }

    private fun applyBackground(w: Window, dark: Boolean) {
        // Solid black, the same as the island.
        w.setBackgroundDrawable(GradientDrawable().apply {
            cornerRadius = ctx.dp(24)
            setColor(0xFF000000.toInt())
        })
        w.setElevation(0f)
    }

    private fun place(v: Float) {
        val d = dialog ?: return
        val w = d.window ?: return
        val lp = w.attributes
        val y = (baseY + v).roundToInt()
        if (lp.y == y) return
        lp.y = y
        w.attributes = lp
    }

    private fun settle(to: Float, velocity: Float) {
        spring.cancel()
        spring.spring.finalPosition = to
        spring.spring.setStiffness(if (to == 0f) 340f else 520f).setDampingRatio(if (to == 0f) 0.8f else 1f)
        spring.setStartVelocity(velocity)
        spring.start()
    }

    fun hide(velocity: Float = 0f) {
        if (dialog == null || leaving) return
        handler.removeCallbacks(autoHide)
        leaving = true
        settle(-(baseY + heightPx + ctx.dp(30)), min(velocity, -1500f))
    }

    /** Remove at once (screen off). */
    fun hideNow() {
        handler.removeCallbacks(autoHide)
        spring.cancel()
        remove()
    }

    private fun remove() {
        leaving = false
        val d = dialog ?: return
        dialog = null
        try { d.dismiss() } catch (_: Exception) {}
    }

}
