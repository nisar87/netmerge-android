package dev.netmerge.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/**
 * Notifications that say something once (not the merging notification): a new version, and mobile data used by
 * merging. Each is shown at most once (per version, per day), on its own channel, so the user can turn them off in
 * Android's settings without losing the merging notification.
 */
object Alerts {
    private const val CHANNEL = "alerts"
    private const val UPDATE = 10
    private const val DATA = 11
    /** Without a daily limit: a notice once a day when merging has used this much mobile data. */
    const val DATA_NOTICE_BYTES = 1_000_000_000L

    private fun p(c: Context) = c.getSharedPreferences("alerts", Context.MODE_PRIVATE)

    /** title: a string resource with its arguments (also logged, in English: "alert: <title>"); text: shown below it. */
    private fun show(c: Context, id: Int, title: Int, titleArgs: Array<Any>, text: String, tab: String) {
        c.logged("show a notification") {
            val shown = c.getString(title, *titleArgs)
            val nm = c.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, c.getString(R.string.alert_channel), NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(c, 100 + id,
                Intent(c, MainActivity::class.java).putExtra("tab", tab).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(id, Notification.Builder(c, CHANNEL)
                .setContentTitle(shown)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setSmallIcon(R.drawable.ic_merge)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build())
            // in English whatever the phone's language: test scripts look for "alert: Daily mobile data limit reached"
            EventLog.add(c, "alert: " + c.english().getString(title, *titleArgs))
        }
    }

    /** A newer version: once per version. */
    fun update(c: Context, r: Updates.Release) {
        if (p(c).getString("update", null) == r.name) return
        p(c).edit().putString("update", r.name).apply()
        show(c, UPDATE, R.string.alert_update_title, arrayOf<Any>(r.name), c.getString(R.string.alert_update_text), "home")
    }

    /** Merging used up the daily limit: once a day. */
    fun limitReached(c: Context, mb: Long) {
        if (!onceToday(c, "limit")) return
        show(c, DATA, R.string.alert_daily_limit_title, arrayOf<Any>(), c.getString(R.string.alert_daily_limit_text, mb), "settings")
    }

    /** Merging used up the monthly limit: once a day while it lasts. */
    fun monthlyReached(c: Context, gb: Long) {
        if (!onceToday(c, "monthly")) return
        show(c, DATA, R.string.alert_monthly_limit_title, arrayOf<Any>(), c.getString(R.string.alert_monthly_limit_text, gb), "settings")
    }

    /** 75% and 90% of the monthly limit: each once per billing month. */
    fun monthlyWarning(c: Context, pct: Int, usedMB: Long, gb: Long, period: String) {
        val key = "warn$pct"
        if (p(c).getString(key, null) == period) return
        p(c).edit().putString(key, period).apply()
        if (pct == 90) p(c).edit().putString("warn75", period).apply() // no 75% notice after the 90% one
        show(c, DATA, R.string.alert_monthly_warning_title, arrayOf<Any>(pct),
            c.getString(R.string.alert_monthly_warning_text, "%.1f".format(usedMB / 1000.0), gb), "settings")
    }

    /** No daily limit and merging used a lot of mobile data today: once a day. */
    fun dataUsed(c: Context, mb: Long) {
        if (!onceToday(c, "data")) return
        show(c, DATA, R.string.alert_data_used_title, arrayOf<Any>(mb), c.getString(R.string.alert_data_used_text), "settings")
    }

    private fun onceToday(c: Context, what: String): Boolean {
        val day = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())
        if (p(c).getString(what, null) == day) return false
        p(c).edit().putString(what, day).apply()
        return true
    }
}
