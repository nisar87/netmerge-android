package dev.netmerge.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.compose.runtime.mutableStateOf
import org.json.JSONObject
import kotlin.concurrent.thread

/** The fast download now (or the last one), for the screen; kept while the app runs. */
object FastDownloads {
    val state = mutableStateOf(FastDownload.State())

    /** Starts a fast download of [url] (one at a time). Returns false when one is already running. */
    fun start(ctx: Context, url: String, wifiOnly: Boolean = false, slowMobileKbps: Int = 0): Boolean {
        if (state.value.running) return false
        state.value = FastDownload.State(running = true, phase = ctx.getString(R.string.download_phase_starting))
        val i = Intent(ctx, DownloadService::class.java).putExtra(DownloadService.EXTRA_URL, url)
            .putExtra(DownloadService.EXTRA_WIFI_ONLY, wifiOnly).putExtra(DownloadService.EXTRA_SLOW_MOBILE, slowMobileKbps)
        if (ctx.logged("start the download service") { ctx.startForegroundService(i) } == null) {
            state.value = FastDownload.State(finished = true, error = ctx.getString(R.string.download_error_start),
                phase = ctx.getString(R.string.download_phase_could_not_start))
            return false
        }
        return true
    }

    fun cancel(ctx: Context) {
        ctx.logged("cancel the download") {
            ctx.startService(Intent(ctx, DownloadService::class.java).setAction(DownloadService.ACTION_CANCEL))
        }
    }

    /** Opens a downloaded file in an app that shows it, or Android's Downloads when none does. */
    fun open(ctx: Context, uri: android.net.Uri, mime: String) {
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime.ifEmpty { "*/*" })
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(view)
        } catch (e: android.content.ActivityNotFoundException) {
            ctx.logged("open Downloads") {
                ctx.startActivity(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }
}

/**
 * Runs a fast download in the foreground (Android would slow or stop it in the background), with a notification that
 * shows the progress, the speed and how Wi-Fi and mobile data share it, and a Cancel button. At the end a notification
 * "Downloaded <name>" opens the file. Test scripts read the result from files/download.json.
 */
class DownloadService : Service() {
    @Volatile private var job: FastDownload? = null
    private var lastShown = 0L
    private var wake: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            val j = job
            if (j != null) j.cancel() else { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
            return START_NOT_STICKY
        }
        // a start must go to the foreground at once, even when it is turned away
        goForeground(progress(getString(R.string.download_phase_starting), -1, ""))
        val url = intent?.getStringExtra(EXTRA_URL)
        if (url == null || job != null) {
            if (job == null) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
            return START_NOT_STICKY
        }
        val only = if (intent.getBooleanExtra(EXTRA_WIFI_ONLY, false)) DualNetworks.Kind.WIFI else null
        val j = FastDownload(applicationContext, url, only, intent.getIntExtra(EXTRA_SLOW_MOBILE, 0))
        job = j
        hold(true)
        thread(name = "fast-download") {
            val end = try {
                j.run { s -> FastDownloads.state.value = s; show(s) }
            } catch (e: Throwable) {
                EventLog.error(this, "fast download", e)
                FastDownload.State(finished = true, error = getString(R.string.download_failed_kind, e.javaClass.simpleName),
                    phase = getString(R.string.download_phase_failed))
            }
            FastDownloads.state.value = end
            writeResult(end)
            hold(false)
            job = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            finished(end)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Android ended the foreground time for downloads (API 35: about 6 hours a day). */
    override fun onTimeout(startId: Int, fgsType: Int) {
        EventLog.add(this, "download: Android ended its foreground time")
        job?.cancel()
    }

    override fun onDestroy() {
        job?.cancel()
        hold(false)
        super.onDestroy()
    }

    private fun hold(on: Boolean) {
        logged("keep the phone awake for a download") {
            if (on) {
                wake = getSystemService(android.os.PowerManager::class.java)
                    .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "NetMerge:download").apply { acquire(3 * 3600_000L) }
                @Suppress("DEPRECATION")
                wifiLock = getSystemService(android.net.wifi.WifiManager::class.java)
                    ?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "NetMerge:download")?.apply { acquire() }
            } else {
                wake?.let { if (it.isHeld) it.release() }
                wifiLock?.let { if (it.isHeld) it.release() }
                wake = null
                wifiLock = null
            }
        }
    }

    private fun goForeground(n: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(ID, n)
        } catch (e: Exception) {
            EventLog.error(this, "run a download in the foreground", e)
        }
    }

    private fun channels(nm: NotificationManager) {
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.download_channel_progress), NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_DONE, getString(R.string.download_channel_done), NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun progress(title: String, percent: Int, text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        channels(nm)
        val open = PendingIntent.getActivity(this, 30, Intent(this, MainActivity::class.java).putExtra("tab", "test")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val cancel = PendingIntent.getService(this, 31, Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_merge)
            .setContentIntent(open)
            .setProgress(100, percent.coerceAtLeast(0), percent < 0)
            .addAction(Notification.Action.Builder(null, getString(R.string.download_cancel), cancel).build())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()
    }

    /** The progress notification, at most once a second. */
    private fun show(s: FastDownload.State) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastShown < 1000) return
        lastShown = now
        val title = if (s.name.isNotEmpty()) s.name else s.phase
        val text = if (s.done > 0 || s.size > 0) statusLine(this, s) else s.phase
        logged("update the download notification") { getSystemService(NotificationManager::class.java).notify(ID, progress(title, s.percent, text)) }
    }

    private fun finished(s: FastDownload.State) {
        logged("show the download's end") {
            val nm = getSystemService(NotificationManager::class.java)
            channels(nm)
            if (!s.ok) {
                if (s.cancelled) { nm.cancel(DONE_ID); return@logged }
                nm.notify(DONE_ID, Notification.Builder(this, CHANNEL_DONE)
                    .setContentTitle(getString(R.string.download_failed_title))
                    .setContentText(s.error ?: "")
                    .setSmallIcon(R.drawable.ic_merge)
                    .setContentIntent(PendingIntent.getActivity(this, 32, Intent(this, MainActivity::class.java).putExtra("tab", "test")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                    .setAutoCancel(true)
                    .build())
                return@logged
            }
            val open = PendingIntent.getActivity(this, 33, Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_OPEN_DOWNLOAD, s.uri.toString()).putExtra(MainActivity.EXTRA_OPEN_MIME, s.mime)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val total = s.wifiBytes + s.mobileBytes
            val text = resultLine(this, s) +
                (if (total > 0 && s.mobileBytes > 0) " · " + getString(R.string.share_wifi_mobile, s.wifiBytes * 100 / total, s.mobileBytes * 100 / total) else "")
            nm.notify(DONE_ID, Notification.Builder(this, CHANNEL_DONE)
                .setContentTitle(getString(R.string.download_done, s.name))
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_merge)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build())
        }
    }

    /** For test scripts: files/download.json (no address or file name: sizes, the split and the outcome). */
    private fun writeResult(s: FastDownload.State) {
        logged("write the download's result") {
            java.io.File(filesDir, "download.json").writeText(JSONObject()
                .put("done", true).put("ok", s.ok).put("error", s.error ?: "").put("size", s.size).put("bytes", s.done)
                .put("wifi", s.wifiBytes).put("mobile", s.mobileBytes).put("secs", s.secs).put("mbps", s.mbps)
                .put("note", s.note ?: "").put("shared", s.shared).put("at", System.currentTimeMillis()).toString())
        }
    }

    companion object {
        const val EXTRA_URL = "dev.netmerge.android.download.URL"
        const val EXTRA_WIFI_ONLY = "dev.netmerge.android.download.WIFI_ONLY"
        const val EXTRA_SLOW_MOBILE = "dev.netmerge.android.download.SLOW_MOBILE"
        const val ACTION_CANCEL = "dev.netmerge.android.download.CANCEL"
        private const val CHANNEL = "download"
        private const val CHANNEL_DONE = "download-done"
        private const val ID = 20
        private const val DONE_ID = 21

        fun sizeText(c: Context, b: Long): String = when {
            b < 0 -> "?"
            b >= 1_000_000_000 -> c.getString(R.string.unit_gb, "%.2f".format(b / 1e9))
            b >= 1_000_000 -> c.getString(R.string.unit_mb, "%.1f".format(b / 1e6))
            else -> c.getString(R.string.unit_kb, "%.0f".format(b / 1e3))
        }

        /** "45% · 38.2 Mbps · Wi-Fi 70% · Mobile 30%" */
        fun statusLine(c: Context, s: FastDownload.State): String {
            val total = s.wifiBytes + s.mobileBytes
            return listOfNotNull(
                if (s.percent >= 0) c.getString(R.string.percent, s.percent) else sizeText(c, s.done),
                c.getString(R.string.unit_mbps, "%.1f".format(s.mbps)),
                if (total > 0) c.getString(R.string.share_wifi, s.wifiBytes * 100 / total) else null,
                if (total > 0) c.getString(R.string.share_mobile, s.mobileBytes * 100 / total) else null,
            ).joinToString(" · ")
        }

        /** "1.20 GB in 35 s, 274.3 Mbps" */
        fun resultLine(c: Context, s: FastDownload.State): String =
            c.getString(R.string.download_result, sizeText(c, s.size.coerceAtLeast(s.done)), "%.0f".format(s.secs), "%.1f".format(s.mbps))
    }
}
