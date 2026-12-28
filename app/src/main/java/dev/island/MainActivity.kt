package dev.island

import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.reflect.KMutableProperty0

class MainActivity : Activity() {
    private lateinit var prefs: IslandPrefs
    private lateinit var overlayStatus: TextView
    private lateinit var overlayButton: Button
    private lateinit var notifStatus: TextView
    private lateinit var notifButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = IslandPrefs(this)
        val pad = dpi(20)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            clipToPadding = false
            addView(col, MATCH_PARENT, WRAP_CONTENT)
            setOnApplyWindowInsetsListener { v, ins ->
                val s = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(pad, s.top + pad, pad, s.bottom + pad)
                ins
            }
        }
        setContentView(scroll)

        col.addView(label(32f, Palette.WHITE, 700).apply { text = "Island" })
        col.addView(label(14f, Palette.SECONDARY, 400, 4).apply {
            text = "A Dynamic Island for your Pixel: music, notifications, calls and charging around the camera."
        }, lp(top = 6))

        section(col, "Setup")
        card(col).apply {
            val (s1, b1) = permissionRow(this, "Island overlay", "Draws the island over the status bar (Accessibility).")
            overlayStatus = s1; overlayButton = b1
            b1.setOnClickListener { openAccessibility() }
            val (s2, b2) = permissionRow(this, "Notification access", "Needed for music, notifications and calls.")
            notifStatus = s2; notifButton = b2
            b2.setOnClickListener { openNotificationAccess() }
            addView(label(12f, Palette.SECONDARY, 400, 4).apply {
                text = "If Android says the setting is restricted: Settings › Apps › Island › ⋮ › Allow restricted settings, then try again."
            }, lp(top = 10))
        }

        section(col, "Show")
        card(col).apply {
            toggle(this, "Island", "Turn everything on or off", prefs::enabled)
            toggle(this, "Pill when idle", "Keep a small pill around the camera", prefs::showIdle)
            toggle(this, "Music", "Album art and controls while playing", prefs::music)
            toggle(this, "Notifications", "Show new notifications", prefs::notifications)
            toggle(this, "iPhone-style banners", "Frosted banner under the island instead of inside it", prefs::banners)
            toggle(this, "Apps shrink into the island", "When you go home from music, a call, a delivery or a timer", prefs::absorb)
            toggle(this, "Calls", "Answer, decline and call timer", prefs::calls)
            toggle(this, "Live activities", "Swiggy, Zomato, Blinkit, Uber, Maps, timers, downloads", prefs::live)
            toggle(this, "Charging & low battery", null, prefs::charging)
            toggle(this, "Ring / silent / vibrate", null, prefs::ringer)
        }

        section(col, "Size & position")
        card(col).apply {
            slider(this, "Width", 60, 240, " dp", prefs::widthDp)
            slider(this, "Height", 20, 64, " dp", prefs::heightDp)
            slider(this, "Move down", -30, 30, " dp", prefs::offsetYDp)
            slider(this, "Move right", -80, 80, " dp", prefs::offsetXDp)
            slider(this, "Wide pill limit", 30, 100, "% of screen", prefs::maxWidePct)
            slider(this, "Popup time", 2, 10, " s", prefs::popupSeconds)
            addView(Button(context).apply {
                text = "Reset size"
                isAllCaps = false
                setOnClickListener { prefs.resetSize(); recreate() }
            }, lp(top = 8))
        }

        section(col, "Try it")
        card(col).apply {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            listOf("Notify" to "notification", "Delivery" to "live", "Charge" to "charging", "Silent" to "silent").forEach { (name, kind) ->
                row.addView(Button(context).apply {
                    text = name
                    isAllCaps = false
                    setOnClickListener {
                        val c = IslandHub.controller
                        if (c == null) Toast.makeText(context, "Turn on the Island overlay first", Toast.LENGTH_SHORT).show()
                        else c.preview(kind)
                    }
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }
            addView(row)
        }

        section(col, "Gestures")
        card(col).apply {
            addView(label(14f, Palette.SECONDARY, 400, 12).apply {
                text = "Tap: expand music or call, open a notification\n" +
                    "Swipe down: expand, or pull down the notification shade\n" +
                    "Swipe up: close or dismiss\n" +
                    "Long press: open the app (or these settings when idle)\n" +
                    "Hidden automatically in landscape."
                setLineSpacing(0f, 1.3f)
            })
        }
    }

    override fun onResume() {
        super.onResume()
        val overlayOn = isAccessibilityOn()
        overlayStatus.text = if (overlayOn) "On" else "Off"
        overlayStatus.setTextColor(if (overlayOn) Palette.GREEN else Palette.ORANGE)
        overlayButton.visibility = if (overlayOn) View.GONE else View.VISIBLE
        val notifOn = getSystemService(NotificationManager::class.java)
            .isNotificationListenerAccessGranted(ComponentName(this, IslandNotificationListener::class.java))
        notifStatus.text = if (notifOn) "On" else "Off"
        notifStatus.setTextColor(if (notifOn) Palette.GREEN else Palette.ORANGE)
        notifButton.visibility = if (notifOn) View.GONE else View.VISIBLE
    }

    private fun isAccessibilityOn(): Boolean {
        if (IslandHub.controller != null) return true
        val me = ComponentName(this, IslandService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabled.split(':').any { it.equals(me, ignoreCase = true) }
    }

    private fun openAccessibility() {
        val cn = ComponentName(this, IslandService::class.java)
        val detail = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
            .putExtra(Intent.EXTRA_COMPONENT_NAME, cn.flattenToString())
        try { startActivity(detail) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
    }

    private fun openNotificationAccess() {
        val cn = ComponentName(this, IslandNotificationListener::class.java)
        val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, cn.flattenToString())
        try { startActivity(detail) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
    }

    // ------------------------------------------------------------------ tiny UI kit

    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dpi(top) }

    private fun section(parent: LinearLayout, title: String) {
        parent.addView(label(13f, Palette.SECONDARY, 600).apply { text = title.uppercase(); letterSpacing = 0.06f }, lp(top = 26))
    }

    private fun card(parent: LinearLayout) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply { setColor(0xFF1C1C1F.toInt()); cornerRadius = dp(22) }
        setPadding(dpi(18), dpi(14), dpi(18), dpi(14))
        parent.addView(this, lp(top = 8))
    }

    private fun permissionRow(parent: LinearLayout, title: String, sub: String): Pair<TextView, Button> {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(16f, Palette.WHITE, 500).apply { text = title })
            addView(label(13f, Palette.SECONDARY, 400, 3).apply { text = sub }, lp(top = 2))
        }
        val status = label(14f, Palette.ORANGE, 600)
        val button = Button(this).apply { text = "Turn on"; isAllCaps = false }
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(status, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dpi(8); marginEnd = dpi(8) })
        row.addView(button)
        parent.addView(row, lp(top = 6))
        return status to button
    }

    private fun toggle(parent: LinearLayout, title: String, sub: String?, prop: KMutableProperty0<Boolean>) {
        val sw = Switch(this).apply { isChecked = prop.get() }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dpi(8), 0, dpi(8))
            val texts = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(16f, Palette.WHITE, 500).apply { text = title })
                if (sub != null) addView(label(13f, Palette.SECONDARY, 400, 2).apply { text = sub }, lp(top = 2))
            }
            addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(sw)
            setOnClickListener { sw.toggle() }
        }
        sw.setOnCheckedChangeListener { _, on -> prop.set(on) }
        parent.addView(row)
    }

    private fun slider(parent: LinearLayout, title: String, min: Int, max: Int, unit: String, prop: KMutableProperty0<Int>) {
        val value = label(14f, Palette.SECONDARY, 500).apply { fontFeatureSettings = "tnum" }
        fun show(v: Int) { value.text = "$v$unit" }
        show(prop.get())
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(label(16f, Palette.WHITE, 500).apply { text = title }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(value)
        }
        val bar = SeekBar(this).apply {
            this.min = min
            this.max = max
            progress = prop.get()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    show(p)
                    prop.set(p)
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        parent.addView(head, lp(top = 10))
        parent.addView(bar, lp(top = 4))
    }
}
