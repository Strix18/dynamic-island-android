package dev.island

import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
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

internal data class MediaSnapshot(
    val title: String,
    val artist: String,
    val art: Bitmap?,
    val accent: Int,
    val playing: Boolean,
    val duration: Long,
    val position: Long,
    val canSeek: Boolean,
)

internal data class NotifInfo(
    val key: String,
    val title: String,
    val text: String,
    val avatar: Drawable?,
    val appIcon: Drawable?,
    val contentIntent: PendingIntent?,
)

internal data class CallInfo(
    val key: String,
    val name: String,
    val avatar: Drawable?,
    val answer: PendingIntent?,
    val decline: PendingIntent?,
    val content: PendingIntent?,
    val startWall: Long,
    val pkg: String = "",
) {
    val chronoBase: Long get() = SystemClock.elapsedRealtime() - (System.currentTimeMillis() - startWall)
}

/** One-line status shown in the compact pill: charging, low battery, ring mode. */
internal data class InfoSpec(
    val icon: Int?,
    val iconColor: Int,
    val left: String?,
    val leftColor: Int,
    val right: String?,
    val rightColor: Int,
    val battery: Int? = null,
    val charging: Boolean = false,
)

private fun Context.chrono(sp: Float, color: Int) = Chronometer(this).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    setTextColor(color)
    typeface = Typeface.create(Typeface.DEFAULT, 600, false)
    fontFeatureSettings = "tnum"
    includeFontPadding = false
}

/** The app card that shrinks into the island when you go home (black, with the app's icon). */
internal class AbsorbView(ctx: Context) : FrameLayout(ctx) {
    private val icon = ImageView(ctx)

    init {
        addView(icon, LayoutParams(dpi(64), dpi(64), Gravity.CENTER))
    }

    fun bind(d: android.graphics.drawable.Drawable?) = icon.setImageDrawable(d)

    // Fading a near-full-screen view must not allocate a full-screen layer every frame.
    override fun hasOverlappingRendering() = false
}

// ---------------------------------------------------------------- compact (pill-height) views

internal class CompactMediaView(ctx: Context) : FrameLayout(ctx) {
    private val art = ImageView(ctx).apply { roundCorners(null) }
    private val eq = EqualizerView(ctx)

    init {
        addView(art, LayoutParams(0, 0, Gravity.START or Gravity.CENTER_VERTICAL))
        addView(eq, LayoutParams(dpi(18), dpi(14), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dpi(14) })
    }

    fun bind(s: MediaSnapshot, pillH: Int) {
        val size = pillH - dpi(10)
        val lp = art.layoutParams as LayoutParams
        if (lp.width != size) {
            lp.width = size; lp.height = size; lp.marginStart = dpi(5)
            art.layoutParams = lp
        }
        art.setArt(s.art, 5)
        eq.color = s.accent
        eq.playing = s.playing
    }
}

internal class CompactInfoView(ctx: Context) : FrameLayout(ctx) {
    private val leftIcon = ImageView(ctx)
    private val leftText = ctx.label(13f, Palette.WHITE, 600)
    private val rightText = ctx.label(13f, Palette.WHITE, 600).apply { fontFeatureSettings = "tnum" }
    private val battery = BatteryView(ctx)

    init {
        val left = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(leftIcon, LinearLayout.LayoutParams(dpi(16), dpi(16)).apply { marginEnd = dpi(5) })
            addView(leftText)
        }
        val right = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(rightText)
            addView(battery, LinearLayout.LayoutParams(dpi(25), dpi(12)).apply { marginStart = dpi(6) })
        }
        addView(left, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = dpi(14) })
        addView(right, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dpi(14) })
    }

    /** Width each side of the camera needs (without the outer margin). */
    fun sideWidths(s: InfoSpec, withText: Boolean): Pair<Float, Float> {
        val showText = withText && s.left != null
        var l = 0f
        if (s.icon != null) l += dp(16) + if (showText) dp(5) else 0f
        if (showText) l += leftText.paint.measureText(s.left)
        var r = 0f
        if (s.right != null) r += rightText.paint.measureText(s.right)
        if (s.battery != null) r += dp(31)
        return l to r
    }

    fun bind(s: InfoSpec, withText: Boolean = true) {
        if (s.icon != null) {
            leftIcon.visibility = View.VISIBLE
            leftIcon.setImageResource(s.icon)
            leftIcon.imageTintList = android.content.res.ColorStateList.valueOf(s.iconColor)
            (leftIcon.layoutParams as LinearLayout.LayoutParams).marginEnd = if (withText && s.left != null) dpi(5) else 0
        } else leftIcon.visibility = View.GONE
        leftText.visibility = if (s.left != null && withText) View.VISIBLE else View.GONE
        leftText.text = s.left
        leftText.setTextColor(s.leftColor)
        rightText.visibility = if (s.right != null) View.VISIBLE else View.GONE
        rightText.text = s.right
        rightText.setTextColor(s.rightColor)
        if (s.battery != null) {
            battery.visibility = View.VISIBLE
            battery.set(s.battery, s.charging)
        } else battery.visibility = View.GONE
    }
}

internal class CompactCallView(ctx: Context) : FrameLayout(ctx) {
    private val icon = ctx.icon(R.drawable.ic_call, Palette.GREEN)
    private val chrono = ctx.chrono(13f, Palette.GREEN)

    init {
        addView(icon, LayoutParams(dpi(16), dpi(16), Gravity.START or Gravity.CENTER_VERTICAL).apply { marginStart = dpi(15) })
        addView(chrono, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dpi(15) })
    }

    fun bind(c: CallInfo) {
        chrono.base = c.chronoBase
        chrono.start()
    }
}

// ---------------------------------------------------------------- expanded views

internal class NotificationView(ctx: Context) : LinearLayout(ctx) {
    private val avatar = ImageView(ctx).apply { roundCorners(null) }
    private val badge = ImageView(ctx).apply {
        background = oval(0xFF000000.toInt())
        val p = dpi(2)
        setPadding(p, p, p, p)
    }
    private val title = ctx.label(15f, Palette.WHITE, 600)
    private val time = ctx.label(12f, Palette.SECONDARY).apply { text = "now" }
    private val body = ctx.label(14f, Palette.SECONDARY, 400, 2)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val box = FrameLayout(ctx).apply {
            addView(avatar, FrameLayout.LayoutParams(dpi(46), dpi(46)))
            addView(badge, FrameLayout.LayoutParams(dpi(21), dpi(21), Gravity.BOTTOM or Gravity.END))
        }
        addView(box, LayoutParams(dpi(50), dpi(50)))
        val head = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LayoutParams(0, WRAP_CONTENT, 1f))
            addView(time, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dpi(8) })
        }
        val col = LinearLayout(ctx).apply {
            orientation = VERTICAL
            addView(head, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(body, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dpi(3) })
        }
        addView(col, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dpi(12) })
    }

    fun bind(n: NotifInfo, inset: Int) {
        setPadding(dpi(16), inset, dpi(20), dpi(14))
        title.text = n.title
        body.text = n.text
        body.visibility = if (n.text.isBlank()) View.GONE else View.VISIBLE
        avatar.setAvatar(n.avatar ?: n.appIcon)
        if (n.avatar != null && n.appIcon != null) {
            badge.visibility = View.VISIBLE
            badge.setImageDrawable(n.appIcon)
        } else badge.visibility = View.GONE
    }
}

internal class CallView(ctx: Context) : LinearLayout(ctx) {
    var onAnswer: () -> Unit = {}
    var onDecline: () -> Unit = {}

    private val avatar = ImageView(ctx).apply { roundCorners(null) }
    private val name = ctx.label(16f, Palette.WHITE, 600)
    private val status = ctx.label(13f, Palette.SECONDARY).apply { text = "Incoming call" }
    private val chrono = ctx.chrono(13f, Palette.GREEN)
    private val decline = ctx.circleButton(R.drawable.ic_call_end, Palette.RED, 11)
    private val answer = ctx.circleButton(R.drawable.ic_call, Palette.GREEN, 12)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(avatar, LayoutParams(dpi(46), dpi(46)))
        val col = LinearLayout(ctx).apply {
            orientation = VERTICAL
            addView(name)
            addView(status, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dpi(4) })
            addView(chrono, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dpi(4) })
        }
        addView(col, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dpi(12); marginEnd = dpi(8) })
        addView(decline, LayoutParams(dpi(46), dpi(46)))
        addView(answer, LayoutParams(dpi(46), dpi(46)).apply { marginStart = dpi(12) })
        decline.setOnClickListener { onDecline() }
        answer.setOnClickListener { onAnswer() }
    }

    fun bind(c: CallInfo, incoming: Boolean, inset: Int) {
        setPadding(dpi(16), inset, dpi(16), dpi(14))
        name.text = c.name
        avatar.setAvatar(c.avatar)
        status.visibility = if (incoming) View.VISIBLE else View.GONE
        chrono.visibility = if (incoming) View.GONE else View.VISIBLE
        if (incoming) chrono.stop() else { chrono.base = c.chronoBase; chrono.start() }
        answer.visibility = if (incoming && c.answer != null) View.VISIBLE else View.GONE
        decline.visibility = if (c.decline != null) View.VISIBLE else View.GONE
    }
}

internal class MediaExpandedView(ctx: Context) : LinearLayout(ctx) {
    var onPrev: () -> Unit = {}
    var onToggle: () -> Unit = {}
    var onNext: () -> Unit = {}
    var onOpen: () -> Unit = {}
    var onSeek: (Long) -> Unit = {}

    private val art = ImageView(ctx).apply { roundCorners(12f) }
    private val title = ctx.label(16f, Palette.WHITE, 600)
    private val artist = ctx.label(14f, Palette.SECONDARY)
    private val eq = EqualizerView(ctx)
    private val seek = SeekView(ctx)
    private val prev = ctx.plainButton(R.drawable.ic_prev, 8)
    private val play = ctx.plainButton(R.drawable.ic_play, 7)
    private val next = ctx.plainButton(R.drawable.ic_next, 8)

    init {
        orientation = VERTICAL
        val head = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(art, LayoutParams(dpi(56), dpi(56)))
            val col = LinearLayout(ctx).apply {
                orientation = VERTICAL
                addView(title)
                addView(artist, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dpi(3) })
            }
            addView(col, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dpi(14) })
            addView(eq, LayoutParams(dpi(24), dpi(18)).apply { marginStart = dpi(10); marginEnd = dpi(4) })
        }
        addView(head, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(seek, LayoutParams(MATCH_PARENT, dpi(30)).apply { topMargin = dpi(10) })
        val controls = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            addView(prev, LayoutParams(dpi(46), dpi(46)))
            addView(play, LayoutParams(dpi(54), dpi(54)).apply { marginStart = dpi(34); marginEnd = dpi(34) })
            addView(next, LayoutParams(dpi(46), dpi(46)))
        }
        addView(controls, LayoutParams(MATCH_PARENT, dpi(54)).apply { topMargin = dpi(2) })

        art.setOnClickListener { onOpen() }
        prev.setOnClickListener { onPrev() }
        play.setOnClickListener { onToggle() }
        next.setOnClickListener { onNext() }
        seek.onSeek = { onSeek(it) }
    }

    fun bind(s: MediaSnapshot, inset: Int) {
        setPadding(dpi(18), inset, dpi(18), dpi(10))
        art.setArt(s.art, 14)
        title.text = s.title
        artist.text = s.artist
        eq.color = s.accent
        eq.playing = s.playing
        play.setImageResource(if (s.playing) R.drawable.ic_pause else R.drawable.ic_play)
        seek.accent = s.accent
        seek.canSeek = s.canSeek
        seek.set(s.position, s.duration)
    }

    fun updateProgress(position: Long, duration: Long) = seek.set(position, duration)
}
