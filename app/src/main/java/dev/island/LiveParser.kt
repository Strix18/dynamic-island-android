package dev.island

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Turns an ongoing notification into a [LiveInfo], or returns null if it is just a background
 * "app is running" notification that should stay out of the island.
 */
internal object LiveParser {

    /** Apps whose ongoing notifications are order / ride / trip tracking. */
    private val TRACKING_APPS = setOf(
        // Food & grocery
        "in.swiggy.android", "com.application.zomato", "com.grofers.customerapp", "com.grofers.customerapp.lit",
        "com.zeptoconsumerapp", "com.bigbasket.mobileapp", "com.dunzo.user", "com.Dominos", "com.done.faasos",
        "com.ubercab.eats", "com.dd.doordash", "com.grubhub.android", "com.instacart.client", "com.global.foodpanda.android",
        "com.mcdonalds.mobileapp", "in.amazon.mShop.android.shopping", "com.amazon.mShop.android.shopping",
        "com.flipkart.android", "com.myntra.android", "com.jio.mart", "com.licious",
        // Rides & travel
        "com.ubercab", "com.olacabs.customer", "com.rapido.passenger", "com.theporter.android.customerapp",
        "com.lyft.android", "ee.mtakso.client", "com.namma.yatri", "in.redbus.android", "com.makemytrip",
        "com.ixigo.train.ixitrain", "com.goibibo", "com.cleartrip.android", "in.irctc.railconnect",
        "com.google.android.apps.maps", "com.waze", "com.indigo.mobile", "com.airindia",
        // Payments / misc tracking
        "com.google.android.apps.walletnfcrel",
    )

    /** System and housekeeping packages that are never interesting. */
    private val IGNORE = setOf(
        "android", "com.android.systemui", "com.android.providers.downloads.ui", "com.google.android.gms",
        "com.google.android.as", "com.google.android.apps.wellbeing", "com.android.vending.billing",
    )

    private val LIVE_CATEGORIES = setOf(
        Notification.CATEGORY_NAVIGATION, Notification.CATEGORY_PROGRESS,
        Notification.CATEGORY_STOPWATCH, Notification.CATEGORY_WORKOUT,
        Notification.CATEGORY_LOCATION_SHARING,
    )

    private const val FLAG_PROMOTED_ONGOING = 0x00040000 // Notification.FLAG_PROMOTED_ONGOING (API 36)
    private const val EXTRA_REQUEST_PROMOTED = "android.requestPromotedOngoing"
    private const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"

    private val MINUTES = Regex("""(\d{1,3})(?:\s*[-–]\s*(\d{1,3}))?\s*(mins?\b|minutes?\b|hrs?\b|hours?\b)""",RegexOption.IGNORE_CASE)
    private val CLOCK = Regex("""\b(\d{1,2}:\d{2})\s*([AaPp]\.?[Mm]\.?)?""")
    private val KM = Regex("""(\d+(?:\.\d+)?)\s*(km|m)\b""", RegexOption.IGNORE_CASE)

    fun parse(ctx: Context, sbn: StatusBarNotification, rankingMap: NotificationListenerService.RankingMap?): LiveInfo? {
        val n = sbn.notification
        val pkg = sbn.packageName
        if (pkg in IGNORE) return null
        val ex = n.extras
        val template = ex.getString(Notification.EXTRA_TEMPLATE).orEmpty()
        if (template.contains("MediaStyle") || ex.containsKey(Notification.EXTRA_MEDIA_SESSION)) return null
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null

        val ongoing = sbn.isOngoing || n.flags and Notification.FLAG_FOREGROUND_SERVICE != 0
        val promoted = n.flags and FLAG_PROMOTED_ONGOING != 0 || ex.getBoolean(EXTRA_REQUEST_PROMOTED)
        if (!ongoing && !promoted) return null

        if (rankingMap != null) {
            val r = NotificationListenerService.Ranking()
            if (rankingMap.getRanking(sbn.key, r) && r.importance in 0..NotificationManager.IMPORTANCE_MIN) return null
        }

        var progress = ex.getInt(Notification.EXTRA_PROGRESS, 0)
        var max = ex.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        var indeterminate = ex.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)
        var accent = n.color
        val progressStyle = template.contains("ProgressStyle")
        if (progressStyle && Build.VERSION.SDK_INT >= 36) {
            try {
                val st = Notification.Builder.recoverBuilder(ctx, n).style as? Notification.ProgressStyle
                if (st != null) {
                    progress = st.progress
                    val sum = st.progressSegments.sumOf { it.length }
                    max = if (sum > 0) sum else 100
                    indeterminate = st.isProgressIndeterminate
                    if (accent == 0 || accent == Notification.COLOR_DEFAULT) {
                        st.progressSegments.firstOrNull()?.color?.let { accent = it }
                    }
                }
            } catch (_: Throwable) {}
        }
        val metric = readMetric(ex)
        var chronoWhen: Long? = if (ex.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) && n.`when` > 0) n.`when` else null
        var countDown = chronoWhen != null && ex.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)
        if (metric?.chronoWhen != null) { chronoWhen = metric.chronoWhen; countDown = metric.countDown }
        val chrono = chronoWhen != null
        val tracking = pkg in TRACKING_APPS
        val hasProgress = indeterminate || max > 0

        val isLive = promoted || progressStyle || tracking || chrono || hasProgress || metric != null || n.category in LIVE_CATEGORIES
        if (!isLive) return null

        var title = (ex.getCharSequence(Notification.EXTRA_TITLE_BIG) ?: ex.getCharSequence(Notification.EXTRA_TITLE))
            ?.toString()?.trim().orEmpty()
        var text = (ex.getCharSequence(Notification.EXTRA_TEXT) ?: ex.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: ex.getCharSequence(Notification.EXTRA_SUB_TEXT))?.toString()?.trim().orEmpty()

        // Swiggy, Zomato and friends often draw their tracker with a custom layout and leave the
        // standard title/text empty. Inflate that layout and read the text off it.
        val custom = template.contains("DecoratedCustomViewStyle") || n.hasCustomView()
        var extra: List<String> = emptyList()
        if (custom || (title.isEmpty() && text.isEmpty())) {
            extra = remoteTexts(ctx, n).filter { it != title && it != text }
            if (title.isEmpty()) extra.firstOrNull()?.let { title = it; extra = extra.drop(1) }
            if (text.isEmpty() && extra.isNotEmpty()) text = extra.take(2).joinToString(" · ")
        }
        val label = appLabel(ctx, pkg)
        // MetricStyle (Android 17: timers, stopwatches, workouts): "5m timer" etc.
        if (metric != null) {
            if (text.isEmpty()) text = metric.label
            if (title.isEmpty()) title = label
        }
        if (title.isEmpty() && text.isEmpty()) {
            // A tracking app with nothing readable is still worth an icon in the pill.
            if (!tracking && !promoted && !hasProgress && !chrono) return null
            title = label
        }
        if (title.isEmpty()) title = label

        // A plain "X is running in the background" notification with no live data: skip.
        if (!promoted && !progressStyle && !hasProgress && !chrono && !tracking && metric == null && n.category !in LIVE_CATEGORIES) return null

        val critical = ex.getCharSequence(EXTRA_SHORT_CRITICAL_TEXT)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val all = listOf(title, text) + extra
        val short = critical?.take(10)
            ?: metric?.text
            ?: if (chrono) null else eta(all) ?: if (hasProgress && !indeterminate && max > 0) "${(progress * 100L / max)}%" else null

        val appIcon = try { ctx.packageManager.getApplicationIcon(pkg) } catch (_: Exception) { null }
        val large = try { n.getLargeIcon()?.loadDrawable(ctx) } catch (_: Exception) { null }

        return LiveInfo(
            key = sbn.key,
            pkg = pkg,
            title = title,
            text = text,
            appIcon = appIcon,
            largeIcon = large,
            contentIntent = n.contentIntent,
            shortText = short,
            chronoWhen = chronoWhen,
            countDown = countDown,
            progress = progress,
            max = max,
            indeterminate = indeterminate,
            accent = readable(accent),
            updated = sbn.postTime,
        )
    }

    private class Metric(val label: String, val chronoWhen: Long?, val countDown: Boolean, val text: String?)

    /**
     * Android 17's MetricStyle keeps its numbers in "android.metrics": a list of bundles with a
     * label and a value. Timer values carry the elapsed-realtime moment they hit zero (or started).
     */
    @Suppress("DEPRECATION")
    private fun readMetric(ex: android.os.Bundle): Metric? {
        val list = try { ex.getParcelableArrayList<android.os.Bundle>("android.metrics") } catch (_: Exception) { null }
        if (list.isNullOrEmpty()) return null
        val b = list.getOrNull(ex.getInt("android.metrics.criticalIndex", 0)) ?: list[0]
        val label = b.getCharSequence("label")?.toString()?.trim().orEmpty()
        val v = b.getBundle("value") ?: return Metric(label, null, false, null)
        if (v.containsKey("zeroElapsedRealtime")) {
            val zero = v.getLong("zeroElapsedRealtime")
            val down = v.getBoolean("countDown")
            val pausedKey = v.keySet().firstOrNull { it.contains("paus", ignoreCase = true) }
            val paused = pausedKey?.let { v.get(it) as? Long }?.takeIf { it > 0 }
            if (paused != null) {
                // Paused: show the frozen time instead of a running clock.
                val ms = if (down) zero - paused else paused - zero
                return Metric(label, null, down, formatTime(kotlin.math.abs(ms)))
            }
            val wall = System.currentTimeMillis() + (zero - android.os.SystemClock.elapsedRealtime())
            return Metric(label, wall, down, null)
        }
        val text = v.keySet().filter { !it.startsWith("_") }.firstNotNullOfOrNull { k ->
            when (val x = v.get(k)) {
                is CharSequence -> x.toString()
                is Long -> if (k.contains("millis", true) || k.contains("duration", true)) formatTime(x) else x.toString()
                is Number -> x.toString()
                else -> null
            }
        }
        return Metric(label, null, false, text?.take(10))
    }

    /** "Arriving in 12-15 mins" → "15 min", "ETA 8:45 PM" → "8:45 PM", "1.2 km away" → "1.2 km". */
    private fun eta(texts: List<String>): String? {
        for (t in texts) MINUTES.find(t)?.let { m ->
            val v = m.groupValues[2].ifEmpty { m.groupValues[1] }
            val unit = m.groupValues[3].lowercase()
            return if (unit.startsWith("h")) "$v hr" else "$v min"
        }
        for (t in texts) CLOCK.find(t)?.let { m ->
            val ampm = m.groupValues[2].replace(".", "").uppercase()
            return if (ampm.isEmpty()) m.groupValues[1] else "${m.groupValues[1]} $ampm"
        }
        for (t in texts) KM.find(t)?.let { m -> return "${m.groupValues[1]} ${m.groupValues[2].lowercase()}" }
        return null
    }

    @Suppress("DEPRECATION")
    private fun Notification.hasCustomView() = contentView != null || bigContentView != null

    @Suppress("DEPRECATION")
    private fun remoteTexts(ctx: Context, n: Notification): List<String> {
        val rv = n.bigContentView ?: n.contentView ?: return emptyList()
        return try {
            val parent = FrameLayout(ctx)
            val v = rv.apply(ctx, parent)
            val out = ArrayList<String>()
            fun walk(x: View) {
                if (x.visibility != View.VISIBLE) return
                if (x is TextView) x.text?.toString()?.trim()?.takeIf { it.isNotEmpty() && it.length < 120 }?.let(out::add)
                if (x is ViewGroup) for (i in 0 until x.childCount) walk(x.getChildAt(i))
            }
            walk(v)
            out.distinct()
        } catch (_: Throwable) { emptyList() }
    }

    /** Use the app's brand colour if it shows up on black, otherwise white. */
    private fun readable(c: Int): Int {
        if (c == 0 || c == Notification.COLOR_DEFAULT) return Palette.WHITE
        val opaque = c or 0xFF000000.toInt()
        val hsv = FloatArray(3)
        Color.colorToHSV(opaque, hsv)
        if (Color.luminance(opaque) < 0.06f && hsv[1] < 0.5f) return Palette.WHITE
        if (hsv[2] < 0.55f) hsv[2] = 0.85f // lift dark brand colours
        return Color.HSVToColor(hsv)
    }

    private fun appLabel(ctx: Context, pkg: String): String = try {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { "" }
}
