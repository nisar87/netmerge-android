package dev.netmerge.android

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.text.format.Formatter
import android.util.SizeF
import android.widget.RemoteViews

/**
 * The home-screen widget: merging on / off / paused / starting, the speed right now, Wi-Fi's and mobile data's share
 * and the mobile data merging used today (and this billing month when a monthly limit is set). The round button starts
 * or stops merging like the quick settings tile; a tap anywhere else opens the app.
 *
 * No periodic updates (updatePeriodMillis 0) and nothing kept awake: the merging service pushes a new picture on each
 * change of state, and every ~6 s from its 2 s stats round while the screen is on (see MergeVpnService).
 */
open class MergeWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) {
        if (ids.isNotEmpty()) hasWidgets = true
        for (id in ids) m.updateAppWidget(id, views(c, m.getAppWidgetOptions(id)))
    }

    override fun onAppWidgetOptionsChanged(c: Context, m: AppWidgetManager, id: Int, options: Bundle) {
        m.updateAppWidget(id, views(c, options)) // before Android 12 the layout is picked by size here
    }

    override fun onEnabled(c: Context) { hasWidgets = true; EventLog.add(c, "widget: added to the home screen") }
    // per size: other sizes may still be placed, so the next update looks again
    override fun onDisabled(c: Context) { hasWidgets = null; EventLog.add(c, "widget: last one of a size removed") }

    override fun onReceive(c: Context, intent: Intent) {
        super.onReceive(c, intent)
        if (intent.action == ACTION_TOGGLE) toggle(c)
    }

    /** The same path as the tile (MergeTileService.onClick): stop, start, or open the app when Android must ask. */
    private fun toggle(c: Context) {
        val on = MergeVpnService.running || MergeVpnService.activeNow
        val prepared = c.logged("check the VPN permission") { VpnService.prepare(c) } == null
        EventLog.add(c, "widget: button tapped, merging=${if (on) "on" else "off"}, prepared=$prepared")
        if (on) {
            c.logged("stop merging from the widget") { c.startService(Intent(c, MergeVpnService::class.java).setAction(MergeVpnService.ACTION_STOP)) }
        } else if (prepared && runCatching { c.startForegroundService(Intent(c, MergeVpnService::class.java)) }
                .onFailure { EventLog.add(c, "widget: could not start the service: ${it.javaClass.simpleName}") }.isSuccess) {
            EventLog.add(c, "widget: service asked to start")
            update(c, force = true)
        } else {
            // Android must ask once for the VPN permission, or does not let the app start a foreground service from
            // the background: the app's screen starts it then (as for the tile)
            EventLog.add(c, "widget: opening the app to start merging")
            c.logged("open the app from the widget") { c.startActivity(openToMerge(c)) }
        }
    }

    enum class Size { TINY, SMALL, LARGE }
    enum class State { ON, OFF, PAUSED, STARTING }

    companion object {
        const val ACTION_TOGGLE = "dev.netmerge.android.WIDGET_TOGGLE"

        /** Shown by the widget while merging (set by the service's stats round; -1: nothing to say yet). */
        @Volatile var mbps = 0.0
        @Volatile var wifiPct = -1
        @Volatile var mobilePct = -1

        /** Whether any widget is on the home screen (null: not known yet; asked once). */
        @Volatile private var hasWidgets: Boolean? = null
        @Volatile private var lastAt = 0L
        @Volatile private var lastState: State? = null

        fun state(): State = when {
            MergeVpnService.batteryPaused -> State.PAUSED
            MergeVpnService.running -> State.ON
            MergeVpnService.activeNow -> State.STARTING
            else -> State.OFF
        }

        /** The stats round's numbers; from the merging service every 2 s. */
        fun setNumbers(bytesPerSecond: Double, wifi: Int, mobile: Int) {
            mbps = bytesPerSecond * 8 / 1e6; wifiPct = wifi; mobilePct = mobile
        }

        /**
         * A new picture for every widget. On a change of state always; otherwise (the stats round) at most every 6 s
         * and only while the screen is on. Cheap when there is no widget: nothing is done after the first look.
         */
        fun update(c: Context, force: Boolean = false) {
            val s = state()
            val changed = s != lastState
            if (s != State.ON) setNumbers(0.0, -1, -1)
            if (!force && !changed) {
                if (SystemClock.elapsedRealtime() - lastAt < 5_500) return
                if (c.getSystemService(PowerManager::class.java)?.isInteractive == false) return
            }
            if (hasWidgets == false) { lastState = s; return }
            c.logged("update the widget") {
                val m = AppWidgetManager.getInstance(c) ?: return@logged
                val ids = allIds(c, m)
                hasWidgets = ids.isNotEmpty()
                if (changed && ids.isNotEmpty()) EventLog.add(c, "widget: shows ${s.name.lowercase()}")
                lastState = s
                lastAt = SystemClock.elapsedRealtime()
                for (id in ids) m.updateAppWidget(id, views(c, m.getAppWidgetOptions(id)))
            }
        }

        private fun openApp(c: Context) = PendingIntent.getActivity(c, 10, Intent(c, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        private fun openToMerge(c: Context) = Intent(c, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("merge", true)

        /** The button: a broadcast to this widget; while Android has not given the VPN permission, the app itself
         *  (only its screen can ask for it). */
        private fun toggleIntent(c: Context): PendingIntent {
            val needsAsk = MergeVpnService.running.not() && MergeVpnService.activeNow.not() &&
                runCatching { VpnService.prepare(c) != null }.getOrDefault(false)
            return if (needsAsk) PendingIntent.getActivity(c, 12, openToMerge(c), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            else PendingIntent.getBroadcast(c, 11, Intent(c, MergeWidget::class.java).setAction(ACTION_TOGGLE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        /** Every NetMerge widget placed, of all three entries in the picker. */
        fun allIds(c: Context, m: AppWidgetManager): IntArray =
            listOf(MergeWidget::class.java, MergeWidgetTiny::class.java, MergeWidgetLarge::class.java)
                .flatMap { m.getAppWidgetIds(ComponentName(c, it)).toList() }.toIntArray()

        /** The launcher can add a widget when the app asks (most do; some older ones do not). */
        fun canPin(c: Context): Boolean = runCatching { AppWidgetManager.getInstance(c).isRequestPinAppWidgetSupported }.getOrDefault(false)

        /** A NetMerge widget is on a home screen now. */
        fun placed(c: Context): Boolean = runCatching {
            allIds(c, AppWidgetManager.getInstance(c)).isNotEmpty()
        }.getOrDefault(false)

        /** Asks the launcher to add the widget (it shows its own confirmation, and places it at 2x1). */
        fun pin(c: Context) {
            c.logged("ask the launcher to add the widget") {
                AppWidgetManager.getInstance(c).requestPinAppWidget(ComponentName(c, MergeWidget::class.java), null, null)
            }
        }

        /** All sizes on Android 12+ (the launcher picks by size); before, the one that fits the widget's size now. */
        fun views(c: Context, options: Bundle?): RemoteViews {
            if (Build.VERSION.SDK_INT >= 31) return RemoteViews(mapOf(
                SizeF(40f, 40f) to build(c, Size.TINY),
                SizeF(110f, 40f) to build(c, Size.SMALL),
                SizeF(170f, 100f) to build(c, Size.LARGE),
            ))
            val h = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0) ?: 0
            val w = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0) ?: 0
            return build(c, when {
                h >= 100 && w >= 170 -> Size.LARGE
                w >= 110 -> Size.SMALL
                else -> Size.TINY
            })
        }

        fun build(c: Context, large: Boolean): RemoteViews = build(c, if (large) Size.LARGE else Size.SMALL)

        /** The 1x1 widget: the button and one short word or number under it. */
        private fun buildTiny(c: Context, s: State): RemoteViews {
            val v = RemoteViews(c.packageName, R.layout.widget_tiny)
            v.setOnClickPendingIntent(android.R.id.background, openApp(c))
            v.setOnClickPendingIntent(R.id.widget_toggle, toggleIntent(c))
            v.setImageViewResource(R.id.widget_toggle, toggleImage(s))
            v.setContentDescription(R.id.widget_toggle, c.getString(
                if (s == State.OFF) R.string.widget_toggle_start else R.string.widget_toggle_stop))
            v.setTextViewText(R.id.widget_speed, when (s) {
                State.ON -> if (mbps >= 0.1) c.getString(R.string.widget_speed, "%.0f".format(mbps)) else c.getString(R.string.widget_idle)
                State.OFF -> c.getString(R.string.widget_status_off)
                State.PAUSED -> c.getString(R.string.widget_tiny_paused)
                State.STARTING -> c.getString(R.string.widget_tiny_starting)
            })
            return v
        }

        private fun toggleImage(s: State) = when (s) {
            State.ON -> R.drawable.widget_toggle_on
            State.STARTING -> R.drawable.widget_toggle_starting
            State.PAUSED -> R.drawable.widget_toggle_paused
            State.OFF -> R.drawable.widget_toggle_off
        }

        /** One layout filled in for the state now. Public for the widget test. */
        fun build(c: Context, size: Size): RemoteViews {
            val s = state()
            if (size == Size.TINY) return buildTiny(c, s)
            val large = size == Size.LARGE
            val v = RemoteViews(c.packageName, if (large) R.layout.widget_large else R.layout.widget_small)
            v.setOnClickPendingIntent(android.R.id.background, openApp(c))
            v.setOnClickPendingIntent(R.id.widget_toggle, toggleIntent(c))
            v.setTextViewText(R.id.widget_status, c.getString(when (s) {
                State.ON -> R.string.widget_status_on
                State.OFF -> R.string.widget_status_off
                State.PAUSED -> R.string.widget_status_paused
                State.STARTING -> R.string.widget_status_starting
            }))
            v.setImageViewResource(R.id.widget_toggle, toggleImage(s))
            v.setContentDescription(R.id.widget_toggle, c.getString(
                if (s == State.OFF) R.string.widget_toggle_start else R.string.widget_toggle_stop))
            v.setTextViewText(R.id.widget_speed, when (s) {
                State.ON -> if (mbps >= 0.1) c.getString(R.string.widget_speed, "%.1f".format(mbps)) else c.getString(R.string.widget_idle)
                State.OFF -> c.getString(R.string.widget_tap_to_start)
                State.PAUSED -> c.getString(R.string.widget_paused_until, MergeVpnService.resumeLevel(c))
                State.STARTING -> c.getString(R.string.widget_please_wait)
            })
            // each network's share: on the 2x1 widget only while merging (otherwise the line above says enough)
            // 2x1 while merging: the speed on top (the button's colour says merging), then each network's share on a
            // line of its own ("Wi-Fi 62% · Mobile 38%" was cut at 2x1)
            if (!large) {
                if (s == State.ON && wifiPct >= 0) {
                    v.setTextViewText(R.id.widget_status, if (mbps >= 0.1) c.getString(R.string.widget_speed, "%.1f".format(mbps)) else c.getString(R.string.widget_status_on))
                    v.setTextViewText(R.id.widget_speed, c.getString(R.string.widget_share_wifi, wifiPct))
                    v.setTextViewText(R.id.widget_share, c.getString(R.string.widget_share_mobile, mobilePct))
                    v.setViewVisibility(R.id.widget_share, android.view.View.VISIBLE)
                } else v.setViewVisibility(R.id.widget_share, android.view.View.GONE)
            }
            if (large) {
                v.setTextViewText(R.id.widget_share,
                    if (s == State.ON && wifiPct >= 0) c.getString(R.string.widget_share, wifiPct, mobilePct)
                    else c.getString(R.string.widget_share_none))
                v.setTextViewText(R.id.widget_today, c.getString(R.string.widget_today,
                    Formatter.formatShortFileSize(c, Usage.mobileToday(c))))
                val gb = Settings.monthlyGB(c)
                if (gb > 0) {
                    v.setTextViewText(R.id.widget_month, c.getString(R.string.widget_month,
                        Formatter.formatShortFileSize(c, Usage.mobileThisMonth(c, Settings.billingDay(c))), gb))
                    v.setViewVisibility(R.id.widget_month, android.view.View.VISIBLE)
                } else v.setViewVisibility(R.id.widget_month, android.view.View.GONE)
            }
            return v
        }
    }
}

/** The widget's 1x1 entry in the picker (the same widget; it changes its layout with its size). */
class MergeWidgetTiny : MergeWidget()

/** The widget's 3x2 entry in the picker. */
class MergeWidgetLarge : MergeWidget()
