package dev.island

import android.accessibilityservice.AccessibilityService
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Decides what the island shows and drives the overlay window. */
internal class IslandController(private val service: AccessibilityService) : IslandView.Host {

    private sealed interface Transient {
        data class Notif(val info: NotifInfo) : Transient
        data class Info(val spec: InfoSpec) : Transient
        data class Live(val key: String) : Transient
    }

    private val ctx: Context = ContextThemeWrapper(service, R.style.Theme_Island)
    private val wm = service.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = IslandPrefs(service)
    private val view = IslandView(ctx).also {
        it.host = this
        it.fixedOrigin = Build.VERSION.SDK_INT >= 34
    }
    private var added = false

    private val lp = WindowManager.LayoutParams(
        1, 1,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        fitInsetsTypes = 0
        windowAnimations = 0
        title = "Island"
    }

    // Geometry, in screen pixels.
    private var screenW = 0
    private var camCx = 0f
    private var camCy = 0f
    private var camD = 0f
    private var landscape = false
    private var screenH = 0

    private val compactMedia = CompactMediaView(ctx)
    private val compactInfo = CompactInfoView(ctx)
    private val compactCall = CompactCallView(ctx)
    private val notifView = NotificationView(ctx)
    private val callView = CallView(ctx)
    private val mediaView = MediaExpandedView(ctx)
    private val compactLive = CompactLiveView(ctx)
    private val liveView = LiveExpandedView(ctx)
    private val absorbView = AbsorbView(ctx)
    private val banner = Banner(service) { lp.token }.also { b ->
        b.onTap = { launch(it.contentIntent, fromIsland = false) }
    }

    /** Foreground app, from accessibility window events; used for the shrink-into-island animation. */
    private var fgPkg: String? = null
    private val homePkg: String? by lazy {
        service.packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), android.content.pm.PackageManager.MATCH_DEFAULT_ONLY,
        )?.activityInfo?.packageName?.takeIf { it != "android" }
    }

    private fun isHome(pkg: String) = pkg == homePkg || pkg.contains("launcher", ignoreCase = true)

    /** Ongoing live notifications (deliveries, rides, timers...), by key. */
    private val lives = LinkedHashMap<String, LiveInfo>()
    private val liveTitles = HashMap<String, String>()

    private val media = MediaTracker(service, handler) { onMediaChanged() }
    private var lingerUntil = 0L
    private var wasPlaying = false
    private var artRef: Bitmap? = null
    private var accent = Palette.WHITE

    private var transient: Transient? = null
    private var incoming: CallInfo? = null
    private var ongoing: CallInfo? = null
    private var expanded = false
    private var hidden = false
    private var mediaExpandedShown = false
    private val seen = HashMap<String, Int>()

    private val clearTransient = Runnable { transient = null; render() }
    private val autoCollapse = Runnable { if (expanded) { expanded = false; render() } }
    private val lingerCheck = Runnable { render() }
    private val ticker = object : Runnable {
        override fun run() {
            if (!mediaExpandedShown) return
            val c = media.current
            mediaView.updateProgress(MediaTracker.position(c?.playbackState), c?.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0)
            handler.postDelayed(this, 500)
        }
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        handler.post { computeGeometry(); render() }
    }

    private var plugged: Boolean? = null
    private var plugShownAt = 0L

    private fun onPlugged() {
        if (!prefs.charging) return
        val now = SystemClock.uptimeMillis()
        if (now - plugShownAt < 4000) return
        plugShownAt = now
        // Let the battery level settle so the popup shows the right percentage.
        handler.postDelayed({ showInfo(chargingSpec(), 3200) }, 150)
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == Intent.ACTION_BATTERY_CHANGED) {
                val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                if (lvl >= 0 && scale > 0) lastLevel = lvl * 100 / scale
                val now = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                val was = plugged
                plugged = now
                if (!isInitialStickyBroadcast && was == false && now) onPlugged()
                return
            }
            if (isInitialStickyBroadcast) return
            when (i.action) {
                Intent.ACTION_POWER_CONNECTED -> onPlugged()
                Intent.ACTION_BATTERY_LOW -> if (prefs.charging) showInfo(lowBatterySpec(), 3500)
                AudioManager.RINGER_MODE_CHANGED_ACTION -> if (prefs.ringer) {
                    showInfo(ringerSpec(i.getIntExtra(AudioManager.EXTRA_RINGER_MODE, -1)), 2000)
                }
                Intent.ACTION_SCREEN_OFF -> {
                    expanded = false
                    transient = null
                    banner.hideNow()
                    render(animate = false)
                }
            }
        }
    }

    init {
        compactInfo.isClickable = false
        callView.onAnswer = { incoming?.answer?.let(::fire) }
        callView.onDecline = { (incoming ?: ongoing)?.decline?.let(::fire) }
        mediaView.onPrev = { media.current?.transportControls?.skipToPrevious() }
        mediaView.onNext = { media.current?.transportControls?.skipToNext() }
        mediaView.onToggle = {
            val c = media.current
            if (MediaTracker.isActive(c?.playbackState)) c?.transportControls?.pause() else c?.transportControls?.play()
        }
        mediaView.onSeek = { media.current?.transportControls?.seekTo(it) }
        mediaView.onOpen = { openMediaApp() }
    }

    // ------------------------------------------------------------------ lifecycle

    fun start() {
        computeGeometry()
        wm.addView(view, lp)
        added = true
        // Grow out of the camera hole.
        view.jumpTo(cameraRect(), camD / 2f)
        render()

        val f = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        if (Build.VERSION.SDK_INT >= 33) service.registerReceiver(receiver, f, Context.RECEIVER_EXPORTED)
        else service.registerReceiver(receiver, f)
        prefs.sp.registerOnSharedPreferenceChangeListener(prefListener)
        onListenerConnected()
    }

    fun stop() {
        if (!added) return
        added = false
        handler.removeCallbacksAndMessages(null)
        prefs.sp.unregisterOnSharedPreferenceChangeListener(prefListener)
        try { service.unregisterReceiver(receiver) } catch (_: Exception) {}
        media.stop()
        try { wm.removeViewImmediate(view) } catch (_: Exception) {}
    }

    fun onListenerConnected() {
        media.start()
        val listener = IslandHub.listener ?: return
        try {
            listener.activeNotifications?.forEach {
                if (isCall(it.notification)) handleCall(it)
                else if (it.packageName != service.packageName) LiveParser.parse(service, it, null)?.let { l ->
                    lives[l.key] = l
                    liveTitles[l.key] = l.title
                }
            }
        } catch (_: Exception) {}
        render()
    }

    fun onConfigChanged() {
        computeGeometry()
        render(animate = false)
    }

    // ------------------------------------------------------------------ geometry

    private fun computeGeometry() {
        val bounds = wm.maximumWindowMetrics.bounds
        screenW = bounds.width()
        screenH = bounds.height()
        landscape = bounds.width() > bounds.height()
        val display = service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val cutout = display?.cutout
        var r: RectF? = null
        if (cutout != null) {
            cutout.cutoutPath?.let { p -> RectF().also { p.computeBounds(it, true) }.takeIf { !it.isEmpty }?.let { r = it } }
            if (r == null && !cutout.boundingRectTop.isEmpty) r = RectF(cutout.boundingRectTop)
        }
        val cam = r
        if (cam != null && cam.top < bounds.height() / 4f) {
            camCx = cam.centerX()
            camCy = cam.centerY()
            camD = min(cam.width(), cam.height())
        } else {
            val top = wm.maximumWindowMetrics.windowInsets.getInsets(WindowInsets.Type.statusBars()).top
            camCx = screenW / 2f
            camCy = max(top, ctx.dpi(24)) / 2f
            camD = ctx.dp(10)
        }
        // First run: size the pill to this phone's camera hole.
        if (!prefs.sp.contains("height")) {
            val camDp = camD / ctx.resources.displayMetrics.density
            prefs.heightDp = max(32, (camDp + 12).roundToInt())
        }
    }

    private fun cameraRect() = RectF(camCx - camD / 2, camCy - camD / 2, camCx + camD / 2, camCy + camD / 2)

    private fun rectAt(cx: Float, top: Float, w: Float, h: Float): RectF {
        val edge = ctx.dp(4)
        val left = if (w >= screenW - 2 * edge) (screenW - w) / 2f else (cx - w / 2f).coerceIn(edge, screenW - w - edge)
        return RectF(left, top, left + w, top + h)
    }

    // ------------------------------------------------------------------ what to show

    private fun render(animate: Boolean = true) {
        if (!added) return
        handler.removeCallbacks(ticker)
        mediaExpandedShown = false

        if (landscape || !prefs.enabled) {
            view.visibility = View.GONE
            setTouchable(false)
            return
        }

        val idleH = ctx.dp(prefs.heightDp)
        val idleW = ctx.dp(prefs.widthDp)
        val top = camCy - idleH / 2f + ctx.dp(prefs.offsetYDp)
        val cx = camCx + ctx.dp(prefs.offsetXDp)
        val expW = screenW - ctx.dp(16)
        val inset = (camCy + camD / 2f - top + ctx.dp(8)).coerceAtLeast(ctx.dp(14)).roundToInt()
        val pillR = idleH / 2f
        val bigR = ctx.dp(42)
        // Wide pills stay between the clock and the system icons (Wi-Fi, signal, battery).
        val maxCompact = max(idleW, min(expW, screenW * prefs.maxWidePct / 100f))
        fun fit(w: Float) = w.coerceIn(min(idleW, maxCompact), maxCompact)
        val sideMargin = ctx.dp(14) + ctx.dp(8)

        fun go(v: View?, w: Float, h: Float, r: Float) {
            hidden = false
            view.visibility = View.VISIBLE
            setTouchable(true)
            view.show(v, rectAt(cx, top, w, h), r, animate)
        }

        // Like iOS: while you're inside the app an activity belongs to, the island steps aside.
        fun inside(pkg: String?) = pkg != null && pkg.isNotEmpty() && pkg == fgPkg && !expanded
        val call = ongoing?.takeIf { prefs.calls && !inside(it.pkg) }
        val inc = incoming?.takeIf { prefs.calls }
        val mediaOn = mediaVisible() && !inside(media.current?.packageName)
        val live = currentLive()?.takeIf { !inside(it.pkg) }
        if (expanded && call == null && live == null && !mediaOn) expanded = false

        val t = transient
        val popLive = (t as? Transient.Live)?.let { lives[it.key] }?.takeIf { prefs.live }
        when {
            inc != null -> {
                callView.bind(inc, true, inset)
                go(callView, expW, inset + ctx.dp(62), bigR)
            }
            t is Transient.Notif -> {
                notifView.bind(t.info, inset)
                go(notifView, expW, inset + ctx.dp(66), bigR)
            }
            popLive != null -> {
                liveView.bind(popLive, inset)
                go(liveView, expW, inset + ctx.dp(LiveExpandedView.heightDp(popLive)), bigR)
            }
            t is Transient.Info -> {
                fun need(withText: Boolean): Float {
                    val (l, r) = compactInfo.sideWidths(t.spec, withText)
                    return max(idleW, camD + 2 * (max(l, r) + sideMargin))
                }
                // Pixel hides Wi-Fi/signal behind its own charging chip for a moment, so the
                // charging pill may use half the screen, like the iPhone's.
                val cap = if (t.spec.charging) max(maxCompact, min(expW, screenW * 0.5f)) else maxCompact
                val withText = need(true) <= cap
                compactInfo.bind(t.spec, withText)
                go(compactInfo, need(withText).coerceIn(min(idleW, cap), cap), idleH, pillR)
            }
            expanded && call != null -> {
                callView.bind(call, false, inset)
                go(callView, expW, inset + ctx.dp(62), bigR)
            }
            expanded && live != null -> {
                liveView.bind(live, inset)
                go(liveView, expW, inset + ctx.dp(LiveExpandedView.heightDp(live)), bigR)
            }
            expanded && mediaOn -> {
                mediaView.bind(snapshot(), inset)
                go(mediaView, expW, inset + ctx.dp(164), bigR)
                mediaExpandedShown = true
                handler.postDelayed(ticker, 500)
            }
            call != null -> {
                compactCall.bind(call)
                go(compactCall, fit(idleW + ctx.dp(84)), idleH, pillR)
            }
            live != null -> {
                compactLive.bind(live, idleH.roundToInt())
                val side = max(ctx.dp(42), compactLive.rightWidth(live))
                val w = max(idleW + ctx.dp(84), camD + 2 * (side + ctx.dp(10)))
                go(compactLive, fit(w), idleH, pillR)
            }
            mediaOn -> {
                compactMedia.bind(snapshot(), idleH.roundToInt())
                go(compactMedia, fit(idleW + ctx.dp(72)), idleH, pillR)
            }
            prefs.showIdle -> go(null, idleW, idleH, pillR)
            else -> {
                // Shrink back into the camera hole, then stop drawing.
                hidden = true
                setTouchable(false)
                val changed = view.show(null, cameraRect(), camD / 2f, animate) {
                    if (hidden) view.visibility = View.INVISIBLE
                }
                if (changed) view.visibility = View.VISIBLE
            }
        }
    }

    private fun currentLive(): LiveInfo? =
        if (!prefs.live) null else lives.values.maxByOrNull { it.updated }

    private fun mediaVisible(): Boolean =
        prefs.music && media.current?.metadata != null && SystemClock.uptimeMillis() < lingerUntil

    private fun onMediaChanged() {
        val c = media.current
        val playing = MediaTracker.isActive(c?.playbackState) && c?.metadata != null
        if (playing) {
            lingerUntil = Long.MAX_VALUE
        } else if (wasPlaying || lingerUntil == Long.MAX_VALUE) {
            // Keep a paused song around for a while so it can be resumed from the island.
            lingerUntil = SystemClock.uptimeMillis() + PAUSED_LINGER_MS
            handler.removeCallbacks(lingerCheck)
            handler.postDelayed(lingerCheck, PAUSED_LINGER_MS + 50)
        }
        wasPlaying = playing
        render()
    }

    private fun snapshot(): MediaSnapshot {
        val c = media.current
        val md = c?.metadata
        val st = c?.playbackState
        val art = md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        if (art !== artRef) {
            artRef = art
            accent = accentColor(art)
        }
        return MediaSnapshot(
            title = md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: md?.description?.title?.toString() ?: "",
            artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                ?: md?.description?.subtitle?.toString()
                ?: appLabel(c?.packageName),
            art = art,
            accent = accent,
            playing = MediaTracker.isActive(st),
            duration = md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0,
            position = MediaTracker.position(st),
            canSeek = st != null && (st.actions and PlaybackState.ACTION_SEEK_TO) != 0L,
        )
    }

    private fun showInfo(spec: InfoSpec, ms: Long) = showTransient(Transient.Info(spec), ms)

    private fun showTransient(t: Transient, ms: Long) {
        transient = t
        handler.removeCallbacks(clearTransient)
        handler.postDelayed(clearTransient, ms)
        render()
    }

    private fun dismissTransient() {
        handler.removeCallbacks(clearTransient)
        transient = null
        render()
    }

    /** Same number the status bar shows (taken from the battery broadcast). */
    private var lastLevel = -1

    private fun batteryLevel() = if (lastLevel >= 0) lastLevel else service.getSystemService(BatteryManager::class.java)
        .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

    private fun chargingSpec(): InfoSpec {
        val level = batteryLevel()
        // iPhone style: "Charging" on the left, green percentage and battery on the right.
        return InfoSpec(null, Palette.WHITE, "Charging", Palette.WHITE, "$level%", Palette.GREEN, level, true)
    }

    private fun lowBatterySpec(): InfoSpec {
        val level = batteryLevel()
        return InfoSpec(null, Palette.RED, "Low Battery", Palette.RED, "$level%", Palette.RED, level, false)
    }

    private fun ringerSpec(mode: Int) = when (mode) {
        AudioManager.RINGER_MODE_SILENT -> InfoSpec(R.drawable.ic_bell_off, Palette.ORANGE, null, Palette.ORANGE, "Silent", Palette.ORANGE)
        AudioManager.RINGER_MODE_VIBRATE -> InfoSpec(R.drawable.ic_vibrate, Palette.WHITE, null, Palette.WHITE, "Vibrate", Palette.WHITE)
        else -> InfoSpec(R.drawable.ic_bell, Palette.WHITE, null, Palette.WHITE, "Ring", Palette.WHITE)
    }

    /** Used by the "Try it" buttons in the app. */
    fun preview(kind: String) {
        when (kind) {
            "charging" -> showInfo(chargingSpec(), 3000)
            "silent" -> showInfo(ringerSpec(AudioManager.RINGER_MODE_SILENT), 2000)
            "live" -> previewLive()
            else -> {
                val icon = try { service.packageManager.getApplicationIcon(service.packageName) } catch (_: Exception) { null }
                showNotification(NotifInfo("preview", "Island", "This is how a new notification looks. Tap to open, swipe up to dismiss, pull down to read more.", null, icon, null))
            }
        }
    }

    /** A pretend food delivery that moves through its stages over ~27 seconds. */
    private fun previewLive() {
        val icon = try { service.packageManager.getApplicationIcon(service.packageName) } catch (_: Exception) { null }
        val key = "preview-live"
        val stages = listOf(
            Triple("Order confirmed", "The restaurant is preparing your food", 15),
            Triple("Out for delivery", "Ravi has picked up your order", 55),
            Triple("Almost there", "Ravi is 600 m away", 90),
        )
        val etas = listOf("25 min", "12 min", "3 min")
        stages.forEachIndexed { i, (title, text, pct) ->
            handler.postDelayed({
                handleLive(LiveInfo(key, service.packageName, title, text, icon, null, null, etas[i], null, false,
                    pct, 100, false, Palette.ORANGE, System.currentTimeMillis()))
            }, i * 9000L)
        }
        handler.postDelayed({
            lives.remove(key); liveTitles.remove(key)
            if ((transient as? Transient.Live)?.key == key) transient = null
            render()
        }, 27_000L)
    }

    // ------------------------------------------------------------------ notifications & calls

    private fun isCall(n: Notification): Boolean =
        n.category == Notification.CATEGORY_CALL ||
            n.extras.getString(Notification.EXTRA_TEMPLATE)?.contains("CallStyle") == true

    fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: NotificationListenerService.RankingMap?) {
        if (sbn.packageName == service.packageName) return
        val n = sbn.notification
        if (isCall(n)) {
            handleCall(sbn)
            return
        }
        val live = LiveParser.parse(service, sbn, rankingMap)
        if (live != null) {
            handleLive(live)
            return
        }
        if (lives.remove(sbn.key) != null) { liveTitles.remove(sbn.key); render() }
        if (!prefs.notifications) return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (sbn.isOngoing || n.flags and Notification.FLAG_FOREGROUND_SERVICE != 0) return
        val ex = n.extras
        if (ex.containsKey(Notification.EXTRA_MEDIA_SESSION)) return
        if (ex.getString(Notification.EXTRA_TEMPLATE)?.contains("MediaStyle") == true) return
        if (rankingMap != null) {
            val ranking = NotificationListenerService.Ranking()
            if (rankingMap.getRanking(sbn.key, ranking)) {
                if (ranking.importance < android.app.NotificationManager.IMPORTANCE_DEFAULT) return
                if (!ranking.matchesInterruptionFilter()) return // respects Do Not Disturb
            }
        }
        val power = service.getSystemService(PowerManager::class.java)
        if (!power.isInteractive) return
        val locked = service.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        if (locked && n.visibility == Notification.VISIBILITY_SECRET) return

        val title = (ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: ex.getCharSequence(Notification.EXTRA_TITLE))?.toString()?.trim().orEmpty()
        val text = (ex.getCharSequence(Notification.EXTRA_TEXT)
            ?: ex.getCharSequence(Notification.EXTRA_BIG_TEXT))?.toString()?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return

        // Skip silent updates of a notification we already showed.
        val hash = (title + "\u0000" + text).hashCode()
        if (seen[sbn.key] == hash) return
        if (n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0 && seen.containsKey(sbn.key)) { seen[sbn.key] = hash; return }
        seen[sbn.key] = hash
        if (seen.size > 200) seen.clear()

        val appIcon = try { service.packageManager.getApplicationIcon(sbn.packageName) } catch (_: Exception) { null }
        val avatar = try { n.getLargeIcon()?.loadDrawable(service) } catch (_: Exception) { null }
        val info = NotifInfo(sbn.key, title.ifEmpty { appLabel(sbn.packageName) }, text, avatar, appIcon, n.contentIntent)
        showNotification(info)
    }

    private fun handleLive(l: LiveInfo) {
        val isNew = !lives.containsKey(l.key)
        val oldTitle = liveTitles[l.key]
        lives[l.key] = l
        liveTitles[l.key] = l.title
        if (!prefs.live) return
        // New activity, or its status changed ("Preparing" -> "Out for delivery"): pop it open briefly.
        val interactive = service.getSystemService(PowerManager::class.java).isInteractive
        val t = transient
        val busy = incoming != null || t is Transient.Notif
        if (interactive && !busy && (isNew || oldTitle != l.title) && !(expanded && currentLive()?.key == l.key)) {
            showTransient(Transient.Live(l.key), prefs.popupSeconds * 1000L)
        } else {
            render()
        }
    }

    fun onNotificationRemoved(sbn: StatusBarNotification) {
        seen.remove(sbn.key)
        var changed = false
        if (lives.remove(sbn.key) != null) { liveTitles.remove(sbn.key); changed = true }
        if ((transient as? Transient.Live)?.key == sbn.key) {
            handler.removeCallbacks(clearTransient)
            transient = null
        }
        if (banner.showingKey == sbn.key) banner.hide()
        if (incoming?.key == sbn.key) { incoming = null; changed = true }
        if (ongoing?.key == sbn.key) { ongoing = null; changed = true }
        val t = transient
        if (t is Transient.Notif && t.info.key == sbn.key) {
            handler.removeCallbacks(clearTransient)
            transient = null
            changed = true
        }
        if (changed) render()
    }

    @Suppress("DEPRECATION")
    private fun handleCall(sbn: StatusBarNotification) {
        val n = sbn.notification
        val ex = n.extras
        val type = ex.getInt(Notification.EXTRA_CALL_TYPE, 0)
        val isIncoming = when (type) {
            Notification.CallStyle.CALL_TYPE_INCOMING, Notification.CallStyle.CALL_TYPE_SCREENING -> true
            Notification.CallStyle.CALL_TYPE_ONGOING -> false
            else -> n.fullScreenIntent != null
        }
        val person = ex.getParcelable<Person>(Notification.EXTRA_CALL_PERSON)
        val name = (person?.name ?: ex.getCharSequence(Notification.EXTRA_TITLE))?.toString() ?: "Call"
        val avatar = try {
            person?.icon?.loadDrawable(service) ?: n.getLargeIcon()?.loadDrawable(service)
        } catch (_: Exception) { null }

        fun action(vararg words: String): PendingIntent? = n.actions?.firstOrNull { a ->
            val t = a.title?.toString()?.lowercase() ?: return@firstOrNull false
            words.any { t.contains(it) }
        }?.actionIntent

        val answer = ex.getParcelable<PendingIntent>(Notification.EXTRA_ANSWER_INTENT) ?: action("answer", "accept")
        val decline = ex.getParcelable<PendingIntent>(Notification.EXTRA_DECLINE_INTENT)
            ?: ex.getParcelable<PendingIntent>(Notification.EXTRA_HANG_UP_INTENT)
            ?: action("decline", "reject", "hang up", "end call", "end")
        val start = if (ex.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER) || n.`when` in 1..System.currentTimeMillis()) {
            n.`when`
        } else System.currentTimeMillis()

        val info = CallInfo(sbn.key, name, avatar, answer, decline, n.contentIntent, start, sbn.packageName)
        if (isIncoming) {
            incoming = info
            if (ongoing?.key == sbn.key) ongoing = null
        } else {
            ongoing = info
            if (incoming?.key == sbn.key) incoming = null
        }
        render()
    }

    // ------------------------------------------------------------------ touches

    override fun onTap() {
        when (val t = transient) {
            is Transient.Notif -> { launch(t.info.contentIntent); dismissTransient(); return }
            is Transient.Info -> { dismissTransient(); return }
            is Transient.Live -> { launch(lives[t.key]?.contentIntent); dismissTransient(); return }
            null -> {}
        }
        if (incoming != null) { launch(incoming?.content); return }
        val live = currentLive()
        if (expanded && ongoing == null && live != null) {
            launch(live.contentIntent)
            expanded = false
            render()
            return
        }
        if (expanded) {
            expanded = false
            render()
        } else if (ongoing != null || live != null || mediaVisible()) {
            expand()
        } else {
            view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        }
    }

    override fun onLongPress() {
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val t = transient
        when {
            t is Transient.Notif -> { launch(t.info.contentIntent); dismissTransient() }
            t is Transient.Live -> { launch(lives[t.key]?.contentIntent); dismissTransient() }
            ongoing != null -> launch(ongoing?.content)
            currentLive() != null -> { launch(currentLive()?.contentIntent); expanded = false; render() }
            mediaVisible() -> openMediaApp()
            else -> openSettings()
        }
    }

    override fun onSwipe(down: Boolean) {
        if (down) {
            if (transient is Transient.Live) { transient = null; handler.removeCallbacks(clearTransient); expand() }
            else if (transient == null && !expanded && (ongoing != null || currentLive() != null || mediaVisible())) expand()
            else if (transient == null && !expanded) service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
        } else {
            when {
                transient != null -> dismissTransient()
                expanded -> { expanded = false; render() }
            }
        }
    }

    override fun onOutside() {
        if (expanded) {
            expanded = false
            render()
        }
    }

    override fun onTouched() {
        if (expanded) scheduleAutoCollapse()
        if (transient != null) {
            // Keep a popup open while it is being touched.
            handler.removeCallbacks(clearTransient)
            handler.postDelayed(clearTransient, prefs.popupSeconds * 1000L)
        }
    }

    override fun onWindowRect(r: Rect) {
        if (!added) return
        // Android 14+: keep the window's top-left fixed and only change its height. Moving the
        // window and the content separately can show a one-frame jump; this way nothing moves.
        val x = if (view.fixedOrigin) 0 else r.left
        val y = if (view.fixedOrigin) 0 else r.top
        val w = if (view.fixedOrigin) screenW else r.width()
        val h = if (view.fixedOrigin) r.bottom else r.height()
        if (lp.x == x && lp.y == y && lp.width == w && lp.height == h) return
        lp.x = x
        lp.y = y
        lp.width = max(1, w)
        lp.height = max(1, h)
        wm.updateViewLayout(view, lp)
        view.setOrigin(x, y)
    }

    private fun setTouchable(touchable: Boolean) {
        val flags = if (touchable) lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        else lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        if (flags != lp.flags) {
            lp.flags = flags
            if (added) wm.updateViewLayout(view, lp)
        }
    }

    private fun expand() {
        expanded = true
        view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        scheduleAutoCollapse()
        render()
    }

    private fun scheduleAutoCollapse() {
        handler.removeCallbacks(autoCollapse)
        handler.postDelayed(autoCollapse, 7000)
    }

    // ------------------------------------------------------------------ helpers

    private fun fire(pi: PendingIntent) {
        try { pi.send() } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun showNotification(info: NotifInfo) {
        if (prefs.banners) {
            // Rest just below the island, like iOS.
            val top = (camCy + ctx.dp(prefs.heightDp) / 2f + ctx.dp(prefs.offsetYDp) + ctx.dp(8)).roundToInt()
            banner.show(info, top, prefs.popupSeconds)
        } else {
            showTransient(Transient.Notif(info), prefs.popupSeconds * 1000L)
        }
    }

    // ------------------------------------------------------------------ app -> island animation

    fun onWindowChanged(pkg: String?) {
        if (pkg == null || pkg == service.packageName || pkg == "com.android.systemui") return
        val prev = fgPkg
        fgPkg = pkg
        if (prev == pkg) return
        if (prefs.absorb && prev != null && isHome(pkg) && islandOwner() == prev) absorb(prev)
        else render()
    }

    /** The app whose activity the island is showing right now. */
    private fun islandOwner(): String? = when {
        prefs.calls && ongoing != null -> ongoing?.pkg
        currentLive() != null -> currentLive()?.pkg
        mediaVisible() -> media.current?.packageName
        else -> null
    }

    /** Going home from that app: it shrinks up and becomes the island (iOS). */
    private fun absorb(pkg: String) {
        if (!added || landscape || !prefs.enabled || transient != null || incoming != null) return
        expanded = false
        val icon = try { iosIcon(service.packageManager.getApplicationIcon(pkg), ctx.dpi(64)) } catch (_: Exception) { null }
        absorbView.bind(icon)
        // Start as the whole app (screen-sized, with the screen's rounded corners), fade in while
        // the system shrinks the app, and get pulled up into the pill.
        // Android's own close animation has shrunk the app towards the middle by the time we hear
        // about it, so pick up from there: a card in the centre, then up into the pill.
        val w = screenW * 0.56f
        val h = screenH * 0.44f
        val cy = screenH * 0.47f
        val card = RectF((screenW - w) / 2f, cy - h / 2f, (screenW + w) / 2f, cy + h / 2f)
        hidden = false
        view.visibility = View.VISIBLE
        view.prepareAbsorb(card, ctx.dp(44), absorbView)
        render()
    }

    private fun launch(pi: PendingIntent?, fromIsland: Boolean = true) {
        pi ?: return
        try {
            // From the island, the app grows out of the pill (iOS); otherwise the normal animation.
            val r = view.pillInView()
            val opts = if (fromIsland && view.isAttachedToWindow && r.width() > 0) {
                ActivityOptions.makeScaleUpAnimation(view, r.left, r.top, r.width(), r.height())
            } else ActivityOptions.makeBasic()
            if (Build.VERSION.SDK_INT >= 36) {
                opts.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS)
            } else if (Build.VERSION.SDK_INT >= 34) {
                opts.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
            }
            pi.send(service, 0, null, null, null, null, opts.toBundle())
        } catch (_: Exception) {}
    }

    private fun openMediaApp() {
        val c = media.current ?: return
        if (c.sessionActivity != null) {
            launch(c.sessionActivity)
        } else {
            service.packageManager.getLaunchIntentForPackage(c.packageName)?.let { startActivity(it) }
        }
        expanded = false
        render()
    }

    private fun openSettings() = startActivity(Intent(service, MainActivity::class.java))

    private fun startActivity(i: Intent) {
        try {
            service.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {}
    }

    private fun appLabel(pkg: String?): String {
        pkg ?: return ""
        return try {
            val pm = service.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) { "" }
    }

    @Suppress("unused")
    private fun Bundle?.orEmpty() = this ?: Bundle.EMPTY

    companion object {
        private const val PAUSED_LINGER_MS = 120_000L
    }
}
