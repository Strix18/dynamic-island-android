package dev.island

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.accessibility.AccessibilityEvent
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** Both services run in the same process; this is how they find each other. */
internal object IslandHub {
    var controller: IslandController? = null
    var listener: IslandNotificationListener? = null
}

/** Hosts the overlay window. Turned on in Settings > Accessibility. */
class IslandService : AccessibilityService() {
    private var controller: IslandController? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        controller?.stop()
        controller = IslandController(this).also {
            IslandHub.controller = it
            it.start()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            controller?.onWindowChanged(event.packageName?.toString())
        }
    }
    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        controller?.onConfigChanged()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        controller?.stop()
        if (IslandHub.controller === controller) IslandHub.controller = null
        controller = null
    }
}

/** Receives notifications (and grants access to music sessions). */
class IslandNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        IslandHub.listener = this
        IslandHub.controller?.onListenerConnected()
    }

    override fun onListenerDisconnected() {
        if (IslandHub.listener === this) IslandHub.listener = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap) {
        IslandHub.controller?.onNotificationPosted(sbn, rankingMap)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        IslandHub.controller?.onNotificationRemoved(sbn)
    }
}

internal class IslandPrefs(ctx: Context) {
    val sp: SharedPreferences = ctx.getSharedPreferences("island", Context.MODE_PRIVATE)

    var enabled by bool("enabled", true)
    var showIdle by bool("showIdle", true)
    var music by bool("music", true)
    var notifications by bool("notifications", true)
    var calls by bool("calls", true)
    var live by bool("live", true)
    var banners by bool("banners", true)
    var absorb by bool("absorb", true)
    var charging by bool("charging", true)
    var ringer by bool("ringer", true)
    var widthDp by int("width", 110)
    var heightDp by int("height", 34)
    var offsetYDp by int("offsetY", 0)
    var offsetXDp by int("offsetX", 0)
    var popupSeconds by int("popupSeconds", 4)
    var maxWidePct by int("maxWidePct", 44)

    fun resetSize() = sp.edit().remove("width").remove("height").remove("offsetY").remove("offsetX").apply()

    private fun bool(key: String, def: Boolean) = object : ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = sp.getBoolean(key, def)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) = sp.edit().putBoolean(key, value).apply()
    }

    private fun int(key: String, def: Int) = object : ReadWriteProperty<Any?, Int> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = sp.getInt(key, def)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Int) = sp.edit().putInt(key, value).apply()
    }
}

/** Follows every active media session and picks the one that is playing. */
internal class MediaTracker(ctx: Context, private val handler: Handler, private val onChange: () -> Unit) {
    private val msm = ctx.getSystemService(MediaSessionManager::class.java)
    private val cn = ComponentName(ctx, IslandNotificationListener::class.java)
    private val callbacks = HashMap<MediaSession.Token, Pair<MediaController, MediaController.Callback>>()
    private var started = false

    var current: MediaController? = null
        private set

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list -> update(list.orEmpty()) }

    fun start() {
        if (started) return
        try {
            msm.addOnActiveSessionsChangedListener(sessionsListener, cn, handler)
            started = true
            update(msm.getActiveSessions(cn))
        } catch (e: SecurityException) {
            // Notification access not granted yet; retried when the listener connects.
        }
    }

    fun stop() {
        if (started) msm.removeOnActiveSessionsChangedListener(sessionsListener)
        callbacks.values.forEach { (c, cb) -> c.unregisterCallback(cb) }
        callbacks.clear()
        current = null
        started = false
    }

    private fun update(list: List<MediaController>) {
        val tokens = list.map { it.sessionToken }.toSet()
        callbacks.keys.filter { it !in tokens }.forEach { t ->
            callbacks.remove(t)?.let { (c, cb) -> c.unregisterCallback(cb) }
        }
        for (c in list) {
            if (c.sessionToken in callbacks) continue
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) = choose()
                override fun onMetadataChanged(metadata: android.media.MediaMetadata?) = choose()
                override fun onSessionDestroyed() {
                    callbacks.remove(c.sessionToken)?.let { (cc, cb) -> cc.unregisterCallback(cb) }
                    choose()
                }
            }
            c.registerCallback(cb, handler)
            callbacks[c.sessionToken] = c to cb
        }
        choose()
    }

    private fun choose() {
        val all = callbacks.values.map { it.first }
        val playing = all.firstOrNull { isActive(it.playbackState) && it.metadata != null }
        val keep = current?.let { cur -> all.firstOrNull { it.sessionToken == cur.sessionToken } }
        current = playing ?: keep ?: all.firstOrNull { it.metadata != null }
        onChange()
    }

    companion object {
        fun isActive(s: PlaybackState?) = when (s?.state) {
            PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING,
            PlaybackState.STATE_FAST_FORWARDING, PlaybackState.STATE_REWINDING,
            PlaybackState.STATE_SKIPPING_TO_NEXT, PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
            PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> true
            else -> false
        }

        fun position(s: PlaybackState?): Long {
            if (s == null) return 0
            var p = s.position
            if (s.state == PlaybackState.STATE_PLAYING && s.lastPositionUpdateTime > 0) {
                p += ((SystemClock.elapsedRealtime() - s.lastPositionUpdateTime) * s.playbackSpeed).toLong()
            }
            return p.coerceAtLeast(0)
        }
    }
}
