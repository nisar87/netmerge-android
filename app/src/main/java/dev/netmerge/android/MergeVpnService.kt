package dev.netmerge.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread

/**
 * The merging VPN: every app's traffic comes in here and the engine sends each connection out on Wi-Fi or mobile
 * data. This app itself is left out of the VPN, so the engine's own connections go straight to the network it picks.
 */
class MergeVpnService : VpnService() {
    // read by Android's network callbacks and the stats thread too
    @Volatile private var nets: DualNetworks? = null
    @Volatile private var stopped = false
    // starting or running (also in the companion, for the widget)
    private var active: Boolean
        get() = activeNow
        set(v) { activeNow = v }
    @Volatile private var generation = 0 // each start gets its own number; threads of an older start stop

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Diagnostics.init(this) // a crash in the service is kept too (Always-on starts it without the screen)
        // who asked: the app or tile (no action), Always-on (Android's own action, or none after a restart), a stop
        event("command: ${intent?.action?.substringAfterLast('.') ?: if (intent == null) "restart by Android" else "start"}" +
            (intent?.extras?.keySet()?.takeIf { it.isNotEmpty() }?.let { " extras=${it.sorted()}" } ?: "") +
            " active=$active paused=$batteryPaused running=$running")
        if (intent?.action == ACTION_STOP) {
            stopMerging()
            stopSelf(startId) // not stopSelf(): a start sent right after this stop must still run
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_CHECK) { // a setting changed on the screen
            if (active) checkBattery() else stopSelf(startId)
            return if (active) START_STICKY else START_NOT_STICKY
        }
        // settings that came with the start (tests): taken also when merging already runs
        if (intent?.hasExtra("ondemand") == true) {
            Settings.setOnDemand(this, intent.getBooleanExtra("ondemand", false))
        }
        if (intent?.hasExtra("roaming") == true) Settings.setRoaming(this, intent.getBooleanExtra("roaming", false))
        if (intent?.hasExtra("limitmb") == true) Settings.setLimitMB(this, intent.getIntExtra("limitmb", 0))
        if (intent?.hasExtra("monthlygb") == true) Settings.setMonthlyGB(this, intent.getIntExtra("monthlygb", 0))
        if (intent?.hasExtra("billingday") == true) Settings.setBillingDay(this, intent.getIntExtra("billingday", 1))
        if (intent?.hasExtra("blocking") == true) {
            Blocklists.setOn(this, intent.getBooleanExtra("blocking", true))
            if (active) thread { logged("load the block lists") { Blocklists.apply(this) } }
        }
        intent?.getStringExtra("exclude")?.let { Excluded.set(this, it, true) }
        intent?.getStringExtra("include")?.let { Excluded.set(this, it, false) }
        if (intent?.hasExtra("batterystop") == true) Settings.setBatteryStop(this, intent.getIntExtra("batterystop", 0))
        if (intent?.hasExtra("batteryresume") == true) Settings.setBatteryResume(this, intent.getIntExtra("batteryresume", 50))
        if (active) { checkBattery(); return START_STICKY } // already starting, running or paused
        active = true
        stopped = false
        batteryPaused = false
        armed = null
        mtu = intent?.getIntExtra("mtu", DEFAULT_MTU)?.takeIf { it in 1280..65535 } ?: DEFAULT_MTU
        goForeground()
        val gen = ++generation
        thread(name = "merge-start") { safeStart(gen) }
        watchBattery()
        MergeWidget.update(this) // "starting"
        return START_STICKY
    }

    private var batteryReceiver: BroadcastReceiver? = null
    /** Whether a fall to the stop level pauses merging. Not while merging was started with the battery already at
     *  or below it (the user asked for it then); it arms once the battery is above the level again. */
    private var armed: Boolean? = null

    /** Android tells us of every change of the battery level (and at once when we register). */
    private fun watchBattery() {
        if (batteryReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = batteryChanged(i)
        }
        batteryReceiver = r
        logged("watch the battery") { registerReceiver(r, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }
    }

    private fun unwatchBattery() {
        batteryReceiver?.let { logged("stop watching the battery") { unregisterReceiver(it) } }
        batteryReceiver = null
    }

    private fun checkBattery() {
        logged("read the battery") { registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }?.let { batteryChanged(it) }
    }

    /**
     * Battery guard: merging pauses when the battery falls to the stop level and starts again once it has charged
     * back to the resume level. While paused the VPN is closed (apps use the phone's normal network) but this
     * service stays, with its notification, to watch the battery.
     */
    @Synchronized
    private fun batteryChanged(i: Intent) {
        val raw = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        if (raw < 0 || !active) return
        val level = raw * 100 / scale
        if (level != batteryLevel && (level % 10 == 0 || batteryLevel < 0)) event("battery: $level%")
        batteryLevel = level
        val stopAt = Settings.batteryStop(this)
        val resumeAt = resumeLevel(this)
        if (batteryPaused) {
            if (stopAt == 0 || level >= resumeAt) resumeAfterBattery(level)
            else showStatus(getString(R.string.merge_status_paused, level, resumeAt))
            return
        }
        if (stopAt == 0) { armed = null; return }
        if (armed == null) armed = level > stopAt
        if (level > stopAt) armed = true
        else if (armed == true) pauseForBattery(level, resumeAt)
    }

    private fun pauseForBattery(level: Int, resumeAt: Int) {
        batteryPaused = true
        Usage.flush(this)
        generation++ // ends the stats thread and any start still under way
        logged("stop the engine for the battery pause") { mobile.Mobile.stop() }
        drainEngine()
        running = false
        nets?.stop()
        nets = null
        MergeTileService.update(this)
        MergeWidget.update(this)
        event("paused: battery $level%, starts again at $resumeAt%")
        showStatus(getString(R.string.merge_status_paused, level, resumeAt))
    }

    private fun resumeAfterBattery(level: Int) {
        batteryPaused = false
        armed = true
        retried = false
        event("resumed: battery $level%")
        showStatus(getString(R.string.merge_status_starting))
        val gen = ++generation
        MergeWidget.update(this)
        thread(name = "merge-start") { safeStart(gen) }
    }

    /** The notification while merging: what it does right now, a tap opens the app, Stop stops. */
    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("merge", getString(R.string.merge_channel), NotificationManager.IMPORTANCE_LOW))
        val open = android.app.PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            android.app.PendingIntent.FLAG_IMMUTABLE)
        val stop = android.app.PendingIntent.getService(this, 1, Intent(this, MergeVpnService::class.java).setAction(ACTION_STOP),
            android.app.PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "merge")
            .setContentTitle(getString(if (batteryPaused) R.string.merge_notification_paused else R.string.merge_notification_on))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_merge)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, getString(R.string.merge_stop), stop).build())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()
    }

    private var shown = ""

    /** Updates the notification's text when it changed (at most every few seconds; costs nothing otherwise). */
    private fun showStatus(text: String) {
        if (text == shown) return
        shown = text
        logged("update the notification") { getSystemService(NotificationManager::class.java).notify(1, notification(text)) }
    }

    /** A merging VPN must run in the foreground (with its notification), or the phone throttles it when the
     *  screen is off. Seen on a Galaxy S26 Ultra: a merged download dropped from about 85 to 26 Mbps. */
    private fun goForeground() {
        val n = notification(getString(R.string.merge_status_starting))
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
            else startForeground(1, n)
        } catch (e: Exception) {
            Log.e(TAG, "ENGINE could not run in the foreground: $e")
            EventLog.error(this, "run in the foreground (the phone may slow merging down)", e)
        }
    }

    private fun safeStart(gen: Int) {
        try {
            startMerging(gen)
        } catch (e: Throwable) {
            // Throwable: a phone whose processor type has no engine library throws UnsatisfiedLinkError (an Error),
            // which ended the start thread silently (seen on a Galaxy A10 with 32-bit Android before armeabi-v7a)
            if (e is VirtualMachineError) throw e
            if (e is LinkageError) problem = getString(R.string.merge_problem_abi, Build.SUPPORTED_ABIS.firstOrNull() ?: "?")
            Log.e(TAG, "ENGINE start failed", e)
            event("start failed: $e")
            EventLog.error(this, "start merging", e)
            drainEngine()
            failed(gen)
        }
    }

    private fun startMerging(gen: Int) {
        val t0 = SystemClock.elapsedRealtime()
        val n = DualNetworks(this) { networksChanged() }.also { nets = it; it.start() }
        // both networks, or after 3 s whichever reaches the internet; a network that comes later joins by itself
        val both = n.awaitStart(3_000, 15_000)
        event("networks found in ${SystemClock.elapsedRealtime() - t0} ms: " +
            DualNetworks.Kind.values().joinToString { "$it ${if (n.network(it) == null) "not up" else if (n.usable(it)) "usable" else "up, no internet"}" } +
            if (both) "" else " (going on with what is there)")
        if (stopped || gen != generation) { event("start: given up, stop asked meanwhile"); return }
        logged("load the block lists") { Blocklists.apply(this) } // the lists already on the phone; fresh ones are fetched below
        val under = forAndroid(n)
        val pfd = Builder()
            .setSession("NetMerge")
            .setMtu(mtu)
            .addAddress("10.111.0.2", 32)
            .addAddress("fd6e:6d65:7267::2", 128)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            // the engine's own DNS address: blocked names are answered there, the rest go to a real DNS server
            .addDnsServer("10.111.0.53")
            .addDnsServer("fd6e:6d65:7267::53")
            .addDisallowedApplication(packageName)
            .apply {
                // apps the user left out of merging use the phone's normal network
                for (pkg in Excluded.get(this@MergeVpnService)) runCatching { addDisallowedApplication(pkg) }
                    .onFailure { event("an app left out is no longer installed: skipped") }
            }
            .setUnderlyingNetworks(under.toTypedArray())
            // Metered or not. Android counts a VPN as metered unless told otherwise, and then apps that upload or sync
            // on Wi-Fi only (photo backup, Play Store updates, cloud backups) waited all the time while merging (the
            // owner's photo upload, 2 January 2027). setMetered(false): the VPN is metered as the networks Android is
            // given (forAndroid): Wi-Fi alone while Wi-Fi is up, so it counts as Wi-Fi; mobile data when there is no
            // Wi-Fi. The owner chose this knowing that part of such an upload may then go over mobile data through
            // the merge; the daily and monthly limits cap it.
            .setMetered(false)
            .establish()
        if (pfd == null) {
            Log.e(TAG, "ENGINE the VPN could not be started (permission?)")
            event("start failed: no VPN (permission?) prepared=${VpnService.prepare(this) == null}")
            failed(gen)
            return
        }
        val json = n.engineJson()
        synchronized(netsLock) { netsGiven = netsKey(json, under) }
        val fd = pfd.detachFd().toLong()
        val err = runCatching { mobile.Mobile.start(fd, mtu.toLong(), json) }.exceptionOrNull()
        drainEngine()
        if (err != null) {
            // "already running": an engine of an earlier start was still there; stop it and try once more
            logged("stop an engine left from before") { mobile.Mobile.stop() }
            val again = runCatching { mobile.Mobile.start(fd, mtu.toLong(), json) }.exceptionOrNull()
            drainEngine()
            event("start: engine said ${err.message}; ${if (again == null) "started on the second try" else "second try failed: ${again.message}"}")
            if (again != null) {
                Log.e(TAG, "ENGINE failed to start: $again")
                runCatching { android.os.ParcelFileDescriptor.adoptFd(fd.toInt()).close() }
                failed(gen)
                return
            }
        }
        if (stopped || gen != generation) {
            // stopped while starting: do not leave this engine running
            event("start: a stop came while starting; engine closed again")
            logged("stop the engine") { mobile.Mobile.stop() }
            drainEngine()
            return
        }
        running = true
        // a change while the engine started was not given to it (networksChanged waits for running): give it now
        networksChanged()
        if (startedAt == 0L) startedAt = SystemClock.elapsedRealtime()
        retried = false
        problem = null
        thread(name = "blocklists") {
            if (logged("download the block lists") { Blocklists.refresh(this) } == true) logged("load the block lists") { Blocklists.apply(this) }
        }
        MergeTileService.update(this)
        MergeWidget.update(this)
        Log.i(TAG, "ENGINE started with $json")
        event("started mtu=$mtu ${if (under.size == 1 && under[0] == n.network(DualNetworks.Kind.WIFI)) "metered-as-wifi" else "metered-as-networks"} $json")
        thread(name = "merge-stats") {
            var lastRx = -1L
            var lastAt = SystemClock.elapsedRealtime()
            var lastMobile = 0L
            var lastBlocked = 0L
            var tick = 0
            var errors = 0
            var statsSaid = ""
            var statsAt = 0L
            // a stop followed at once by a new start must end this loop: it belongs to the old networks
            while (!stopped && gen == generation) {
                SystemClock.sleep(2000)
                try {
                drainEngine()
                val s = mobile.Mobile.stats()
                if (s.isEmpty()) continue
                Log.i(TAG, "ENGINE $s")
                runCatching { java.io.File(filesDir, "engine.json").writeText(s) }
                // a timeline for tests and reports: what each network carried, every 2 s while anything moves, once a
                // minute when nothing does (written every 2 s always, the log kept only the last 10 minutes or so:
                // reports, a few hours apart, had lost what happened before)
                val moved = s.replace(Regex("\"(heapKB|goroutines|share|cap|rtt)\":[-0-9.eE]+"), "")
                if (moved != statsSaid || now0() - statsAt >= 60_000) {
                    event("stats $s")
                    statsSaid = moved
                    statsAt = now0()
                }
                val nets = runCatching { org.json.JSONObject(s).getJSONArray("nets") }.getOrNull() ?: continue
                val all = (0 until nets.length()).map { nets.getJSONObject(it) }
                val rx = all.sumOf { it.getLong("rx") }
                // bytes per second over the time that really passed: the 2 s sleep can last much longer (phone
                // asleep, busy), and dividing by 2 then showed false speed spikes in the notification
                val now = SystemClock.elapsedRealtime()
                val secs = ((now - lastAt) / 1000.0).coerceAtLeast(0.5)
                lastAt = now
                val rate = if (lastRx in 0..rx) (rx - lastRx) / secs else 0.0
                lastRx = rx
                // mobile data used by merging (counted only while Wi-Fi is there too)
                val m = all.firstOrNull { it.getString("name") == "mobile" }
                val mobileNow = if (m == null) 0L else m.getLong("rx") + m.getLong("tx")
                val used = if (mobileNow >= lastMobile) mobileNow - lastMobile else mobileNow // counters restart when mobile rejoins
                lastMobile = mobileNow
                if (n.usable(DualNetworks.Kind.WIFI)) Usage.add(this, used)
                mobilePolicy(rate, n)
                val blocked = runCatching { org.json.JSONObject(mobile.Mobile.blockStats()).getLong("blocked") }.getOrDefault(lastBlocked)
                Usage.addBlocked(this, if (blocked >= lastBlocked) blocked - lastBlocked else blocked)
                lastBlocked = blocked
                if (tick % 1800 == 900) {
                    Diagnostics.maybeSend(this) // every hour while merging (sends when due, on Wi-Fi)
                    checkUpdates()
                }
                if (tick++ % 2 == 0) {
                    val total = all.sumOf { it.getLong("rx") + it.getLong("tx") }.toDouble()
                    val parts = all.filter { total > 0 }.joinToString(" · ") {
                        getString(if (it.getString("name") == "wifi") R.string.share_wifi else R.string.share_mobile, ((it.getLong("rx") + it.getLong("tx")) * 100 / total).toInt())
                    }
                    val mbps = rate * 8 / 1e6
                    val wifiPart = all.firstOrNull { it.getString("name") == "wifi" }
                    val wifiPct = if (total > 0 && wifiPart != null) ((wifiPart.getLong("rx") + wifiPart.getLong("tx")) * 100 / total).toInt() else if (total > 0) 0 else -1
                    MergeWidget.setNumbers(rate, wifiPct, if (wifiPct >= 0) 100 - wifiPct else -1)
                    MergeWidget.update(this) // at most every ~6 s, only while the screen is on and a widget is there
                    showStatus(listOfNotNull(
                        if (mbps >= 0.1) getString(R.string.unit_mbps, "%.1f".format(mbps)) else getString(R.string.merge_status_idle),
                        parts.ifEmpty { null },
                        if (Blocklists.on(this)) Usage.blockedToday(this).let { b -> resources.getQuantityString(R.plurals.merge_status_blocked, b.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), b) } else null,
                    ).joinToString(" · "))
                }
                } catch (e: Throwable) {
                    if (e is VirtualMachineError) throw e
                    // one bad round must not end merging (an uncaught error here would end the app); the first few
                    // are logged, not every 2 s
                    if (errors++ < 5) EventLog.error(this, "merging's 2 s round", e)
                }
            }
        }
    }

    private var busyFor = 0
    private var quietFor = 0

    /**
     * Whether to keep mobile data up, decided every 2 s:
     * - without Wi-Fi: always (it is the only way out);
     * - when merging used up the daily limit for mobile data: no;
     * - "only when it helps" on: up while there is a lot to download, let go after a quiet minute (saves battery);
     * - otherwise: always.
     */
    private fun mobilePolicy(bytesPerSecond: Double, n: DualNetworks) {
        val wifi = n.usable(DualNetworks.Kind.WIFI)
        val held = n.held(DualNetworks.Kind.MOBILE)
        val limit = Settings.limitMB(this).toLong() * 1_000_000
        val today = Usage.mobileToday(this)
        val overDay = limit > 0 && today >= limit
        val monthly = Settings.monthlyGB(this).toLong() * 1_000_000_000
        val month = if (monthly > 0) Usage.mobileThisMonth(this, Settings.billingDay(this)) else 0L
        val overMonth = monthly > 0 && month >= monthly
        val over = overDay || overMonth
        val which = if (overMonth) "monthly" else "daily"
        if (over != overLimit) event("$which limit for mobile data: ${if (over) "reached" else "not reached"} " +
            (if (overMonth) "(${month / 1_000_000} of ${monthly / 1_000_000} MB this month)" else "(${today / 1_000_000} of ${limit / 1_000_000} MB)"))
        if (over && !overLimit) {
            if (overMonth) Alerts.monthlyReached(this, monthly / 1_000_000_000) else Alerts.limitReached(this, today / 1_000_000)
        }
        if (monthly > 0 && !overMonth) {
            val pct = (month * 100 / monthly).toInt()
            if (pct >= 75) Alerts.monthlyWarning(this, if (pct >= 90) 90 else 75, month / 1_000_000, monthly / 1_000_000_000, Usage.periodStart(Settings.billingDay(this)))
        }
        if (limit == 0L && monthly == 0L && today >= Alerts.DATA_NOTICE_BYTES) Alerts.dataUsed(this, today / 1_000_000)
        overWhich = if (over) which else null
        overLimit = over
        onDemand = Settings.onDemand(this)
        if (bytesPerSecond > BUSY) { busyFor++; quietFor = 0 } else if (bytesPerSecond < QUIET) { quietFor++; busyFor = 0 } else { busyFor = 0; quietFor = 0 }
        // without Wi-Fi mobile data carries everything: the quiet minute starts when Wi-Fi is back. Counted on, it
        // let mobile data go the moment Wi-Fi came back after a blip, closing the connections apps had just opened
        // on it (reports, 30 December: 6-15 connections closed at every Wi-Fi blip)
        if (!wifi) quietFor = 0
        val r = roaming()
        if (r != roamingNow) event("roaming: ${if (r) "yes" else "no"} (mobile data while roaming ${if (Settings.roaming(this)) "allowed" else "not allowed"})")
        roamingNow = r
        val (want, why) = when {
            !wifi -> true to "no Wi-Fi"
            roamingNow && !Settings.roaming(this) -> false to "roaming"
            overLimit -> false to "${overWhich ?: "daily"} limit reached"
            !onDemand -> true to "always"
            held -> (quietFor < 30) to "quiet for a minute"
            else -> (busyFor >= 2) to "busy %.0f KB/s".format(bytesPerSecond / 1024)
        }
        if (want != held) {
            n.hold(DualNetworks.Kind.MOBILE, want)
            quietFor = 0
            event((if (want) "mobile held: " else "mobile released: ") + why)
        }
    }

    /**
     * A newer version, checked at most once a day while merging (the screen checks too when it opens): told in a
     * notification, as the app is seldom opened while it merges in the background.
     */
    private fun checkUpdates() {
        if (Updates.checkedToday(this)) return
        thread(name = "updates") {
            logged("check for updates") {
                UpdateState.run(this)
                UpdateState.newer.value?.let { Alerts.update(this, it) }
            }
        }
    }

    /** The phone is roaming on mobile data (abroad, or on another carrier's network). */
    private fun roaming(): Boolean = runCatching {
        getSystemService(android.telephony.TelephonyManager::class.java).isNetworkRoaming
    }.getOrDefault(false)

    /** Guards networksChanged; its own lock (not the service's): it is called with DualNetworks' lock held. */
    private val netsLock = Any()
    /** The networks last given to the engine and Android (see netsKey). */
    private var netsGiven = ""

    private fun netsKey(json: String, under: List<android.net.Network>) = json + " " + under.joinToString(",") { it.networkHandle.toString() }

    /**
     * Gives the engine and Android the networks now. Called from Android's network callbacks and from the stats
     * thread (mobile data held or let go) at the same time; one at a time, each reading the networks inside the
     * lock: two calls running together could read the old and the new list and give them in the wrong order,
     * leaving the engine on networks that were no longer there. The same networks again (Android often tells them
     * several times within a second) are not given again.
     */
    /**
     * The networks Android is told the VPN uses (setUnderlyingNetworks): Wi-Fi alone while it is up and reaches the
     * internet, so apps see Wi-Fi (not metered) and do their Wi-Fi-only uploads and syncs while merging; all of them
     * otherwise. The engine still gets both networks (engineJson).
     */
    private fun forAndroid(n: DualNetworks): List<android.net.Network> {
        val wifi = n.network(DualNetworks.Kind.WIFI)
        return if (wifi != null && n.usable(DualNetworks.Kind.WIFI)) listOf(wifi) else n.all()
    }

    private fun networksChanged() {
        synchronized(netsLock) {
            val n = nets ?: return
            if (!running) return
            val json = n.engineJson()
            val under = forAndroid(n)
            val key = netsKey(json, under)
            if (key == netsGiven) return
            netsGiven = key
            logged("give the engine the networks") { mobile.Mobile.setNetworks(json) }
            logged("tell Android the networks") { setUnderlyingNetworks(under.toTypedArray()) }
            Log.i(TAG, "ENGINE networks now $json")
            event("networks $json")
        }
    }

    /** Starting failed: start again once after 2 s (the earlier VPN may still have been closing), then give up. */
    private var retried = false

    private fun failed(gen: Int) {
        if (gen != generation) return // an older start: whoever ended it (stop, pause) already cleaned up
        nets?.stop()
        nets = null
        if (retried || stopped || gen != generation) {
            event("start: given up${if (stopped) " (stop asked)" else " after the second try"}")
            active = false
            unwatchBattery()
            if (!stopped) problem = getString(R.string.merge_problem_no_start)
            stopForeground(STOP_FOREGROUND_REMOVE)
            MergeWidget.update(this)
            return
        }
        retried = true
        thread(name = "merge-retry") {
            SystemClock.sleep(2000)
            if (!stopped && gen == generation) {
                event("start: trying again")
                safeStart(gen)
            }
        }
    }

    private fun stopMerging() {
        // a stop followed by onDestroy comes here twice: clean up again (harmless), but log and report only once
        val again = stopped
        Usage.flush(this)
        generation++
        stopped = true
        active = false
        batteryPaused = false
        unwatchBattery()
        logged("stop the engine") { mobile.Mobile.stop() } // always: an engine of a start that had not finished must not be left running
        drainEngine()
        running = false
        startedAt = 0
        MergeTileService.update(this)
        MergeWidget.update(this)
        nets?.stop()
        nets = null
        logged("leave the foreground") { stopForeground(STOP_FOREGROUND_REMOVE) }
        if (again) return
        Log.i(TAG, "ENGINE stopped")
        event("stopped")
        Diagnostics.maybeSend(this)
    }

    /** Into NetMerge's log (EventLog; tests read files/events.log and files/engine.json with "adb shell run-as"). */
    private fun event(what: String) = EventLog.add(this, what)
    private fun now0() = SystemClock.elapsedRealtime()

    /** The engine's own lines (failed connections, network changes, panics), into the same log. */
    private fun drainEngine() {
        val s = runCatching { mobile.Mobile.events() }.getOrNull() ?: return
        if (s.isNotEmpty()) for (l in s.lines()) event(if (l.startsWith("engine")) l else "engine $l")
    }

    override fun onDestroy() {
        if (active) event("service: closed by Android while merging")
        stopMerging()
        super.onDestroy()
    }

    override fun onRevoke() {
        event("VPN taken away (another VPN app, or the user in Android's settings)")
        problem = getString(R.string.merge_problem_revoked)
        stopMerging()
        super.onRevoke()
    }

    // Android tells "low on memory" many times a minute on some phones (Galaxy A7 2018: levels 10 and 15 in turn, about
    // 20 lines in 3 minutes, burying the rest of the log): one line per level change or per 10 minutes, with how many
    // were not written, and this app's own memory then (so a report shows whether NetMerge is the one using it)
    private var memSaidAt = 0L
    private var memSaidLevel = 0
    private var memUnsaid = 0

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level < TRIM_MEMORY_RUNNING_LOW) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (level <= memSaidLevel && now - memSaidAt < 10 * 60_000L) { memUnsaid++; return }
        val rt = Runtime.getRuntime()
        val mine = runCatching { android.os.Debug.getPss() / 1024 }.getOrDefault(-1L)
        event("memory: the phone is low on memory (level $level" + (if (memUnsaid > 0) "; told $memUnsaid more times since the last line" else "") +
            "); NetMerge uses $mine MB, Java heap ${(rt.totalMemory() - rt.freeMemory()) shr 20} MB")
        memSaidAt = now; memSaidLevel = level; memUnsaid = 0
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        event("app swiped away from recents (merging=${running})")
    }

    companion object {
        const val ACTION_STOP = "dev.netmerge.android.MERGE_STOP"
        /** Look at the battery again now (a battery setting changed). */
        const val ACTION_CHECK = "dev.netmerge.android.MERGE_CHECK"
        /** Merging is paused until the battery charges back (see batteryChanged). */
        @Volatile var batteryPaused = false
        /** Mobile data is roaming now (merging leaves it alone unless the setting allows it). */
        @Volatile var roamingNow = false
        @Volatile var batteryLevel = -1
        /** The resume level, at least 5 points above the stop level so it cannot flip back and forth. */
        fun resumeLevel(c: Context) = maxOf(Settings.batteryResume(c), Settings.batteryStop(c) + 5)
        /** The VPN's packet size. Bigger packets mean fewer of them for the engine's stack to handle per GB (the
         *  networks themselves still use their own size). Tests can pass "mtu" to compare. */
        const val DEFAULT_MTU = 9000 // phone: about 44 s of processor per GB against 63 s at 1500, same speed
        @Volatile var mtu = DEFAULT_MTU
        /** Mobile data only while there is a lot to download (see mobileOnDemand). Off by default: connections an
         *  app already opened on Wi-Fi stay there (apps reuse them), so a download that started while mobile data
         *  was let go gains less. Worth it only if keeping mobile data up costs real battery (being measured). */
        @Volatile var onDemand = false
        /** Merging used up today's limit for mobile data (shown on the screen). */
        @Volatile var overLimit = false
        /** Which limit was reached: "daily" or "monthly" (null when none). */
        @Volatile var overWhich: String? = null
        private const val BUSY = 1_000_000.0 // bytes per second for 4 s: merging can help, bring mobile data up
        private const val QUIET = 100_000.0 // bytes per second for a minute: nothing to gain, let mobile data go
        @Volatile var running = false
        /** Starting, running or paused for the battery (the widget's "starting" is this without running). */
        @Volatile var activeNow = false
        /** When merging started (elapsedRealtime; 0 while off), for "running for" on the screen. */
        @Volatile var startedAt = 0L
        /** Why merging stopped by itself, for the screen (null: nothing to say). */
        @Volatile var problem: String? = null
    }
}
