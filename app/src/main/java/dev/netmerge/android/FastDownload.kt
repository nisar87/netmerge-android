package dev.netmerge.android

import android.content.ContentValues
import android.content.Context
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Downloads one file over Wi-Fi and mobile data at the same time and saves it to the phone's Downloads.
 *
 * Merging spreads new connections over both networks, but one big download is one connection and stays on one network.
 * This splits the file into pieces (HTTP Range requests); each connection is bound to one network (this app is left out
 * of its own VPN, so it works with merging on or off). Pieces are handed out one at a time, so a faster network simply
 * takes more of them, and they shrink as the end nears.
 *
 * The end: the first measure (docs/feasibility-results.md) lost time at the end while slow mobile connections still held
 * the last pieces and Wi-Fi sat idle. Here an idle connection takes over the back part of the piece that would finish
 * last (work stealing): the piece's owner stops where the taker begins, and the split point is chosen so both end at
 * about the same time (by their speeds and the time a new request takes). No byte is fetched twice.
 *
 * Mobile data follows NetMerge's rules: not while roaming (unless allowed), not past the daily or monthly limit, and
 * what it carried while Wi-Fi was there counts into Usage like merging's. Without Wi-Fi it is the phone's only network
 * and is used as any app would.
 *
 * Privacy: the address and the file's name never go to NetMerge's log; only sizes, speeds, the split and error kinds.
 */
class FastDownload(
    private val ctx: Context,
    private val url: String,
    private val only: DualNetworks.Kind? = null,
    /** Tests only: mobile data held to this speed (kbit/s, all its connections together) to check the end. 0: not. */
    private val slowMobileKbps: Int = 0,
) {

    data class State(
        val running: Boolean = false,
        val phase: String = "",
        val name: String = "",
        val size: Long = -1,          // -1: not known
        val done: Long = 0,
        val mbps: Double = 0.0,
        val wifiBytes: Long = 0,
        val mobileBytes: Long = 0,
        val note: String? = null,     // why mobile data is not used, single stream, ...
        val finished: Boolean = false,
        val ok: Boolean = false,
        val error: String? = null,
        val uri: Uri? = null,
        val mime: String = "",
        val secs: Double = 0.0,
        val shared: Int = 0,          // pieces whose back part another connection took over at the end
        val cancelled: Boolean = false, // ended by Cancel (error then says so)
    ) {
        val percent: Int get() = if (size > 0) (done * 100 / size).toInt().coerceIn(0, 100) else -1
    }

    /** What the server said about the file (one small request). */
    data class Info(val size: Long, val ranges: Boolean, val validator: String?, val etag: String?, val name: String, val mime: String, val finalUrl: URL)

    /** Ends the download with a reason: [shown] in the phone's language for the screen, the message in English for the log. */
    private inner class Fatal(id: Int, vararg args: Any) : Exception(english.getString(id, *args)) {
        val shown: String = ctx.getString(id, *args)
    }

    private val english by lazy { ctx.english() }

    /** A piece of the file: bytes [pos, end) are still to come; end shrinks when another connection takes the back part. */
    private class Piece(start: Long, end: Long, var failedOn: DualNetworks.Kind? = null, var attempts: Int = 0) {
        @Volatile var pos = start
        @Volatile var end = end
        @Volatile var owner: DualNetworks.Kind? = null
        @Volatile var firstByteAt = 0L
        @Volatile var gotSinceFirst = 0L
        @Volatile var askedAt = 0L
        /** Bytes per second this piece arrives at, or 0 when not known yet. */
        fun rate(now: Long): Double {
            val ms = now - firstByteAt
            return if (firstByteAt == 0L || ms < 300 || gotSinceFirst <= 0) 0.0 else gotSinceFirst * 1000.0 / ms
        }
    }

    private val cancelled = AtomicBoolean(false)
    @Volatile private var fatal: Fatal? = null
    private val conns = ConcurrentHashMap.newKeySet<HttpURLConnection>()

    fun cancel() {
        cancelled.set(true)
        conns.forEach { runCatching { it.disconnect() } }
    }

    private fun log(s: String) = EventLog.add(ctx, "download: $s")

    /** Runs the whole download on the calling thread; [report] is called about twice a second. */
    fun run(report: (State) -> Unit): State {
        val t0 = SystemClock.elapsedRealtime()
        var st = State(running = true, phase = ctx.getString(R.string.download_phase_finding))
        report(st)
        val nets = DualNetworks(ctx)
        if (only != DualNetworks.Kind.WIFI) nets.start() else nets.hold(DualNetworks.Kind.WIFI, true)
        var uri: Uri? = null
        var pfd: ParcelFileDescriptor? = null
        try {
            nets.awaitStart(1_000, 10_000)
            val first = pickFirst(nets) ?: throw Fatal(R.string.download_error_no_network)
            st = st.copy(phase = ctx.getString(R.string.download_phase_asking))
            report(st)
            val info = probe(first.second)
            val mobileWhy = mobileRefusal(nets)
            log("begun: size ${if (info.size >= 0) "%.1f MB".format(info.size / 1e6) else "not known"}, " +
                "pieces ${if (info.ranges) "yes" else "no (the server does not allow them)"}, " +
                "first network ${first.first}, mobile data ${mobileWhy?.let { "not used ($it)" } ?: "allowed"}, " +
                "merging ${if (MergeVpnService.running) "on" else "off"}")
            if (info.size >= 0 && !enoughSpace(info.size)) throw Fatal(R.string.download_error_no_space)
            val (u, name) = createEntry(info.name, info.mime)
            uri = u
            val fd = ctx.contentResolver.openFileDescriptor(u, "rw") ?: throw Fatal(R.string.download_error_create)
            pfd = fd
            val ch = FileOutputStream(fd.fileDescriptor).channel
            st = st.copy(name = name, size = info.size, mime = info.mime, uri = u, phase = ctx.getString(R.string.download_phase_downloading))
            report(st)
            val oneStream = !info.ranges || info.size < 0 || info.size < SMALL
            val note = when {
                !info.ranges || info.size < 0 -> ctx.getString(R.string.download_note_no_pieces)
                info.size < SMALL -> ctx.getString(R.string.download_note_small)
                only == DualNetworks.Kind.WIFI -> ctx.getString(R.string.download_note_wifi_asked)
                mobileWhy != null && nets.network(DualNetworks.Kind.WIFI) != null -> ctx.getString(R.string.download_note_wifi_only, refusalText(mobileWhy))
                else -> null
            }
            st = st.copy(note = note)
            val result = if (oneStream) singleStream(info, first, ch, nets, st, t0, report) else pieces(info, ch, nets, st, t0, report)
            if (cancelled.get()) throw Fatal(R.string.download_cancelled)
            fatal?.let { throw it }
            ch.force(false)
            if (info.size >= 0 && ch.size() != info.size) throw Fatal(R.string.download_error_wrong_size)
            runCatching { fd.close() }
            pfd = null
            val v = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            ctx.contentResolver.update(u, v, null, null)
            uri = null // kept
            val secs = (SystemClock.elapsedRealtime() - t0) / 1000.0
            val total = result.wifiBytes + result.mobileBytes
            log("done: %.1f MB in %.1f s, %.1f Mbps, Wi-Fi %d%% / mobile %d%%%s".format(
                total / 1e6, secs, total * 8 / secs / 1e6,
                if (total > 0) result.wifiBytes * 100 / total else 0, if (total > 0) result.mobileBytes * 100 / total else 0,
                tailNote))
            return result.copy(running = false, finished = true, ok = true, phase = ctx.getString(R.string.download_phase_done), secs = secs, uri = u,
                mbps = total * 8 / secs / 1e6, shared = steals.get())
        } catch (e: Throwable) {
            if (e is VirtualMachineError) throw e
            val why = when {
                cancelled.get() -> ctx.getString(R.string.download_cancelled)
                e is Fatal -> e.shown
                else -> ctx.getString(R.string.download_failed_kind, e.javaClass.simpleName)
            }
            log(if (cancelled.get()) "cancelled" else "failed: ${if (e is Fatal) e.message else e.javaClass.simpleName}")
            return st.copy(running = false, finished = true, ok = false, error = why, phase = why, uri = null, cancelled = cancelled.get(),
                secs = (SystemClock.elapsedRealtime() - t0) / 1000.0)
        } finally {
            runCatching { pfd?.close() }
            uri?.let { u -> runCatching { ctx.contentResolver.delete(u, null, null) } } // not kept: no half file in Downloads
            Usage.flush(ctx)
            nets.stop()
        }
    }

    // ---------------------------------------------------------------- the networks and NetMerge's rules

    /** The network for the first request and a single-stream download: Wi-Fi when it reaches the internet. */
    private fun pickFirst(n: DualNetworks): Pair<DualNetworks.Kind, Network>? {
        for (k in listOf(DualNetworks.Kind.WIFI, DualNetworks.Kind.MOBILE)) {
            if (only != null && k != only) continue
            if (k == DualNetworks.Kind.MOBILE && n.network(DualNetworks.Kind.WIFI) != null && mobileRefusal(n) != null) continue
            val net = n.network(k) ?: continue
            if (n.usable(k)) return k to net
        }
        return null
    }

    private fun roaming(n: DualNetworks): Boolean = runCatching {
        val m = n.network(DualNetworks.Kind.MOBILE)
        val caps = m?.let { ctx.getSystemService(android.net.ConnectivityManager::class.java).getNetworkCapabilities(it) }
        val byCaps = caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
        byCaps || ctx.getSystemService(android.telephony.TelephonyManager::class.java).isNetworkRoaming
    }.getOrDefault(false)

    /** Mobile bytes still allowed by the daily and monthly limits (Long.MAX_VALUE: no limit). */
    private fun mobileBudget(): Long {
        var left = Long.MAX_VALUE
        val day = Settings.limitMB(ctx).toLong() * 1_000_000
        if (day > 0) left = minOf(left, day - Usage.mobileToday(ctx))
        val month = Settings.monthlyGB(ctx).toLong() * 1_000_000_000
        if (month > 0) left = minOf(left, month - Usage.mobileThisMonth(ctx, Settings.billingDay(ctx)))
        return left
    }

    /** Why mobile data may not be used next to Wi-Fi now, or null when it may. */
    private fun mobileRefusal(n: DualNetworks): String? = when {
        only == DualNetworks.Kind.WIFI -> "Wi-Fi only asked for"
        roaming(n) && !Settings.roaming(ctx) -> "roaming (allowed in Settings)"
        mobileBudget() <= 0 -> limitName() + " limit for mobile data reached"
        else -> null
    }

    /** A refusal (mobileRefusal, English for the log) as the screen shows it. */
    private fun refusalText(why: String): String = when {
        why == "Wi-Fi only asked for" -> ctx.getString(R.string.download_refusal_wifi_only)
        why.startsWith("roaming") -> ctx.getString(R.string.download_refusal_roaming)
        why.startsWith("monthly") -> ctx.getString(R.string.download_refusal_monthly)
        why.startsWith("daily") -> ctx.getString(R.string.download_refusal_daily)
        else -> why
    }

    private fun limitName(): String {
        val month = Settings.monthlyGB(ctx).toLong() * 1_000_000_000
        return if (month > 0 && Usage.mobileThisMonth(ctx, Settings.billingDay(ctx)) >= month) "monthly" else "daily"
    }

    // ---------------------------------------------------------------- the first request

    private fun open(net: Network, u: URL, range: String?, validator: String?): HttpURLConnection {
        val c = net.openConnection(u) as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("Accept-Encoding", "identity") // byte offsets must be the file's own
        c.setRequestProperty("User-Agent", "NetMerge")
        if (range != null) c.setRequestProperty("Range", range)
        if (validator != null) c.setRequestProperty("If-Range", validator)
        conns += c
        return c
    }

    private fun close(c: HttpURLConnection) {
        conns -= c
        runCatching { c.disconnect() }
    }

    /** Size, whether pieces are allowed, the version (ETag / Last-Modified), name and type: GET bytes=0-0. */
    private fun probe(net: Network): Info {
        val u = runCatching { URL(url) }.getOrNull()?.takeIf { it.protocol == "http" || it.protocol == "https" }
            ?: throw Fatal(R.string.download_error_not_link)
        var c: HttpURLConnection? = null
        try {
            c = open(net, u, "bytes=0-0", null)
            val code = try { c.responseCode } catch (e: IOException) {
                if (cancelled.get()) throw e
                throw Fatal(R.string.download_error_unreachable, e.javaClass.simpleName)
            }
            log("server answered ${code}")
            if (code !in 200..299) throw Fatal(R.string.download_error_code, code)
            val total = c.getHeaderField("Content-Range")?.substringAfter('/', "")?.trim()?.toLongOrNull()
            val ranges = code == 206 && total != null
            val size = if (ranges) total!! else c.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            val etag = c.getHeaderField("ETag")?.takeIf { it.isNotBlank() }
            val lastMod = c.getHeaderField("Last-Modified")?.takeIf { it.isNotBlank() }
            // If-Range takes a strong ETag or a date; a weak ETag ("W/...") cannot be used there
            val validator = etag?.takeIf { !it.startsWith("W/") } ?: lastMod
            val finalUrl = c.url ?: u // after redirects: pieces go straight there
            val mime = c.contentType?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.contains('/') && it != "application/octet-stream" }
            val name = fileName(c.getHeaderField("Content-Disposition"), finalUrl, u, mime)
            return Info(size, ranges, validator, etag, name, mime ?: guessMime(name), finalUrl)
        } finally {
            c?.let { close(it) }
        }
    }

    // ---------------------------------------------------------------- one stream

    private fun singleStream(info: Info, first: Pair<DualNetworks.Kind, Network>, ch: FileChannel, nets: DualNetworks,
                       st0: State, t0: Long, report: (State) -> Unit): State {
        val (kind, net) = first
        val got = AtomicLong(0)
        var err: Throwable? = null
        val t = thread(name = "dl-single") {
            try {
                val c = open(net, info.finalUrl, null, null)
                try {
                    if (c.responseCode !in 200..299) throw Fatal(R.string.download_error_code, c.responseCode)
                    val buf = ByteArray(64 shl 10)
                    c.inputStream.use { inp ->
                        var pos = 0L
                        while (!cancelled.get()) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            writeAt(ch, buf, n, pos)
                            pos += n
                            got.addAndGet(n.toLong())
                        }
                    }
                    if (info.size >= 0 && got.get() != info.size && !cancelled.get()) throw Fatal(R.string.download_error_ended_early)
                } finally { close(c) }
            } catch (e: Throwable) { err = e }
        }
        var counted = 0L
        var st = st0
        val speed = Speed()
        while (t.isAlive) {
            t.join(500)
            val g = got.get()
            if (kind == DualNetworks.Kind.MOBILE && nets.network(DualNetworks.Kind.WIFI) != null) { Usage.add(ctx, g - counted); counted = g }
            st = st.copy(done = g, mbps = speed.mbps(g), wifiBytes = if (kind == DualNetworks.Kind.WIFI) g else 0,
                mobileBytes = if (kind == DualNetworks.Kind.MOBILE) g else 0)
            report(st)
        }
        err?.let { e -> if (!cancelled.get()) throw if (e is Fatal) e else Fatal(R.string.download_error_failed_kind, e.javaClass.simpleName) }
        if (info.size < 0) log("single stream of unknown size: %.1f MB".format(got.get() / 1e6))
        return st.copy(done = got.get())
    }

    // ---------------------------------------------------------------- pieces over both networks

    private val queue = ConcurrentLinkedDeque<Piece>()   // pieces given back (a connection failed, mobile stopped)
    private val active = ConcurrentHashMap.newKeySet<Piece>()
    private val cursor = AtomicLong(0)
    private var size = 0L
    private val written = AtomicLong(0)
    private val perNet = mapOf(DualNetworks.Kind.WIFI to AtomicLong(0), DualNetworks.Kind.MOBILE to AtomicLong(0))
    private val workers = mapOf(DualNetworks.Kind.WIFI to AtomicInteger(0), DualNetworks.Kind.MOBILE to AtomicInteger(0))
    private val failures = mapOf(DualNetworks.Kind.WIFI to AtomicInteger(0), DualNetworks.Kind.MOBILE to AtomicInteger(0))
    private val steals = AtomicInteger(0)
    private val retries = AtomicInteger(0)
    @Volatile private var mobileOff: String? = null
    @Volatile private var tailFrom = 0L // when the last fresh piece was handed out
    private var tailNote = ""

    private fun pieces(info: Info, ch: FileChannel, nets: DualNetworks, st0: State, t0: Long, report: (State) -> Unit): State {
        size = info.size
        mobileOff = mobileRefusal(nets)
        val threads = ArrayList<Thread>()
        val net = HashMap<DualNetworks.Kind, Network>()
        var counted = 0L
        var st = st0
        val speed = Speed()
        val mobileWaitUntil = SystemClock.elapsedRealtime() + 30_000
        var told = mobileOff != null
        while (written.get() < size && !cancelled.get() && fatal == null) {
            // a network with no connections that is up and allowed gets its connections (mobile data may wake late)
            for (k in DualNetworks.Kind.values()) {
                if (only != null && k != only) continue
                if (k == DualNetworks.Kind.MOBILE && mobileOff != null && nets.network(DualNetworks.Kind.WIFI) != null) continue
                if (failures[k]!!.get() >= MAX_FAILURES) continue
                val n = nets.network(k) ?: continue
                if (!nets.usable(k) || workers[k]!!.get() > 0) continue
                if (net[k] != null && net[k] != n) log("$k came back: connections again")
                net[k] = n
                repeat(CONNS) { i ->
                    workers[k]!!.incrementAndGet()
                    threads += thread(name = "dl-$k-$i") { worker(k, n, info, ch) }
                }
            }
            if (workers.values.all { it.get() == 0 } && !hasWork()) break
            if (workers.values.all { it.get() == 0 } && DualNetworks.Kind.values().none { k ->
                    (only == null || k == only) && failures[k]!!.get() < MAX_FAILURES && nets.network(k) != null }) {
                if (SystemClock.elapsedRealtime() - t0 > 30_000) { fatal = Fatal(R.string.download_error_lost); break }
            }
            Thread.sleep(500)
            // mobile data that Wi-Fi is also there for counts against the limits, like merging's
            val m = perNet[DualNetworks.Kind.MOBILE]!!.get()
            if (nets.network(DualNetworks.Kind.WIFI) != null) Usage.add(ctx, m - counted)
            counted = m
            if (mobileOff == null && nets.network(DualNetworks.Kind.WIFI) != null) {
                mobileRefusal(nets)?.let { why ->
                    mobileOff = why
                    log("mobile data left off from here: ${if (why.contains("limit")) why else "roaming"}")
                    st = st.copy(note = ctx.getString(R.string.download_note_wifi_only_from_here, refusalText(why)))
                }
            }
            if (!told && mobileOff == null && only == null && workers[DualNetworks.Kind.MOBILE]!!.get() == 0 &&
                SystemClock.elapsedRealtime() > mobileWaitUntil) {
                told = true
                log("mobile data did not come up: Wi-Fi alone")
                st = st.copy(note = ctx.getString(R.string.download_note_no_mobile))
            }
            val w = perNet[DualNetworks.Kind.WIFI]!!.get()
            st = st.copy(done = written.get(), mbps = speed.mbps(w + m), wifiBytes = w, mobileBytes = m)
            report(st)
        }
        if (cancelled.get() || fatal != null) cancel()
        threads.forEach { it.join(20_000) }
        val m = perNet[DualNetworks.Kind.MOBILE]!!.get()
        if (nets.network(DualNetworks.Kind.WIFI) != null) Usage.add(ctx, m - counted)
        if (fatal == null && !cancelled.get() && written.get() != size) fatal = Fatal(R.string.download_error_not_finished)
        val tail = if (tailFrom > 0) (SystemClock.elapsedRealtime() - tailFrom) / 1000.0 else 0.0
        tailNote = ", last part %.1f s, %d pieces shared at the end, %d retried".format(tail, steals.get(), retries.get())
        return st.copy(done = written.get(), wifiBytes = perNet[DualNetworks.Kind.WIFI]!!.get(), mobileBytes = m)
    }

    private fun hasWork() = cursor.get() < size || queue.isNotEmpty() || active.isNotEmpty()

    /** The next piece for a connection on [k]: one given back, a fresh one, or the back part of a slow one. */
    private fun take(k: DualNetworks.Kind, myRate: Double, myWait: Long): Piece? {
        // given back: preferably one that failed on the other network
        queue.firstOrNull { it.failedOn != k }?.let { if (queue.remove(it)) return it }
        queue.pollFirst()?.let { return it }
        while (true) {
            val start = cursor.get()
            if (start >= size) break
            val left = size - start
            // pieces shrink as the end nears, so the last ones are small and finish together
            val total = workers.values.sumOf { it.get() }.coerceAtLeast(1)
            val len = (left / (total * 2)).coerceIn(MIN_PIECE, MAX_PIECE).coerceAtMost(left)
            if (cursor.compareAndSet(start, start + len)) {
                if (start + len >= size) tailFrom = SystemClock.elapsedRealtime()
                return Piece(start, start + len)
            }
        }
        return steal(k, myRate, myWait)
    }

    /**
     * Takes over the back part of the piece that would end last. Its owner gets bytes at ro, this connection at rs and
     * needs about [wait] ms before its first byte: owner and taker end together when the taker takes
     * s = (rem/ro - wait) / (1/ro + 1/rs) bytes.
     */
    private fun steal(k: DualNetworks.Kind, myRate: Double, wait: Long): Piece? {
        val now = SystemClock.elapsedRealtime()
        var best: Piece? = null
        var bestLeft = 0.0
        for (p in active) {
            val rem = p.end - p.pos
            if (rem < 2 * MIN_STEAL) continue
            var ro = p.rate(now)
            if (ro == 0.0) {
                if (now - p.askedAt < 3_000) continue // just asked: give it its chance
                ro = 10_000.0 // stalled: hardly anything comes
            }
            val secs = rem / ro
            if (secs > bestLeft) { bestLeft = secs; best = p }
        }
        val p = best ?: return null
        val rs = if (myRate > 0) myRate else netRate(k)
        if (rs <= 0) return null
        return synchronized(p) {
            val rem = p.end - p.pos
            var ro = p.rate(now)
            if (ro == 0.0) ro = 10_000.0
            val s = ((rem / ro - wait / 1000.0) / (1 / ro + 1 / rs)).toLong()
            if (s < MIN_STEAL || rem - s < MIN_STEAL / 4) return null
            val from = p.end - s
            val q = Piece(from, p.end)
            p.end = from
            steals.incrementAndGet()
            q
        }
    }

    /** Average bytes per second of one connection on [k] so far (for a connection that has none of its own yet). */
    private fun netRate(k: DualNetworks.Kind): Double {
        val now = SystemClock.elapsedRealtime()
        val r = active.filter { it.owner == k }.map { it.rate(now) }.filter { it > 0 }
        return if (r.isNotEmpty()) r.average() else 100_000.0
    }

    private fun worker(k: DualNetworks.Kind, net: Network, info: Info, ch: FileChannel) {
        val buf = ByteArray(64 shl 10)
        var myRate = 0.0
        var myWait = 500L
        var failedInRow = 0
        try {
            while (!cancelled.get() && fatal == null) {
                if (k == DualNetworks.Kind.MOBILE && mobileOff != null) break
                val p = take(k, myRate, myWait)
                if (p == null) {
                    if (!hasWork()) break
                    Thread.sleep(200) // others still busy: maybe a piece to take over soon
                    continue
                }
                p.owner = k
                p.askedAt = SystemClock.elapsedRealtime()
                active += p
                var c: HttpURLConnection? = null
                try {
                    c = open(net, info.finalUrl, "bytes=${p.pos}-${p.end - 1}", info.validator)
                    val code = c.responseCode
                    if (code == 200) throw Fatal(R.string.download_error_changed)
                    if (code != 206) throw HttpCode(code)
                    // the piece asked for, of the same file
                    val cr = c.getHeaderField("Content-Range") ?: throw HttpCode(-1)
                    val m = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""").find(cr) ?: throw HttpCode(-1)
                    if (m.groupValues[1].toLong() != p.pos) throw HttpCode(-2)
                    m.groupValues[3].toLongOrNull()?.let { if (it != size) throw Fatal(R.string.download_error_changed) }
                    if (info.etag != null) c.getHeaderField("ETag")?.let { if (it != info.etag) throw Fatal(R.string.download_error_changed) }
                    myWait = (SystemClock.elapsedRealtime() - p.askedAt).coerceIn(50, 5_000)
                    val paceFrom = SystemClock.elapsedRealtime()
                    var paced = 0L
                    c.inputStream.use { inp ->
                        while (!cancelled.get() && fatal == null) {
                            if (k == DualNetworks.Kind.MOBILE && mobileOff != null) break
                            if (p.pos >= p.end) break
                            val n = inp.read(buf)
                            if (n < 0) break
                            perNet[k]!!.addAndGet(n.toLong())
                            if (slowMobileKbps > 0 && k == DualNetworks.Kind.MOBILE) {
                                paced += n
                                val due = paced * 8 * CONNS / slowMobileKbps.toLong() // ms this connection may take
                                val ahead = due - (SystemClock.elapsedRealtime() - paceFrom)
                                if (ahead > 0) Thread.sleep(ahead)
                            }
                            if (p.firstByteAt == 0L) p.firstByteAt = SystemClock.elapsedRealtime() else p.gotSinceFirst += n
                            synchronized(p) {
                                val use = minOf(n.toLong(), p.end - p.pos).toInt()
                                if (use > 0) {
                                    writeAt(ch, buf, use, p.pos)
                                    p.pos += use
                                    written.addAndGet(use.toLong())
                                }
                            }
                        }
                    }
                    myRate = p.rate(SystemClock.elapsedRealtime()).takeIf { it > 0 } ?: myRate
                    failedInRow = 0
                } catch (e: Throwable) {
                    if (e is VirtualMachineError) throw e
                    if (e is Fatal) { if (fatal == null) fatal = e; break }
                    if (cancelled.get()) break
                    failedInRow++
                    val f = failures[k]!!.addAndGet(if (e is HttpCode) 3 else 1)
                    if (f <= 6) log("$k piece failed (${if (e is HttpCode) "code ${e.code}" else e.javaClass.simpleName}); given to the other network")
                } finally {
                    active -= p
                    c?.let { close(it) }
                    synchronized(p) {
                        if (p.pos < p.end && !cancelled.get()) {
                            // not done (failed, mobile stopped, the server ended early): back for another connection
                            p.failedOn = k
                            p.attempts++
                            p.firstByteAt = 0; p.gotSinceFirst = 0
                            if (p.attempts > MAX_ATTEMPTS) { if (fatal == null) fatal = Fatal(R.string.download_error_server_failing) }
                            else { queue.addFirst(p); retries.incrementAndGet() }
                        }
                    }
                }
                if (failedInRow >= 3 || failures[k]!!.get() >= MAX_FAILURES) {
                    if (failures[k]!!.get() >= MAX_FAILURES) log("$k left out of this download after repeated failures")
                    break
                }
                if (failedInRow > 0) Thread.sleep(1000L * failedInRow)
            }
        } finally {
            workers[k]!!.decrementAndGet()
        }
    }

    private class HttpCode(val code: Int) : IOException("HTTP $code")

    // ---------------------------------------------------------------- the file

    private fun writeAt(ch: FileChannel, buf: ByteArray, n: Int, pos: Long) {
        val b = ByteBuffer.wrap(buf, 0, n)
        var at = pos
        while (b.hasRemaining()) at += ch.write(b, at)
    }

    private fun enoughSpace(bytes: Long): Boolean = runCatching {
        @Suppress("DEPRECATION")
        val s = android.os.StatFs(android.os.Environment.getExternalStorageDirectory().path)
        s.availableBytes > bytes + 50_000_000
    }.getOrDefault(true)

    /** A new, pending entry in Downloads (hidden from other apps until it is complete) and the name it got. */
    private fun createEntry(name: String, mime: String): Pair<Uri, String> {
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val u = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
            ?: throw Fatal(R.string.download_error_create)
        val real = runCatching {
            ctx.contentResolver.query(u, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: name
        return u to real
    }

    /** Download speed over the last few seconds. */
    private class Speed {
        private val at = ArrayDeque<Pair<Long, Long>>()
        fun mbps(bytes: Long): Double {
            val now = SystemClock.elapsedRealtime()
            at.addLast(now to bytes)
            while (at.size > 2 && now - at.first().first > 3_000) at.removeFirst()
            val (t, b) = at.first()
            return if (now - t < 300) 0.0 else (bytes - b) * 8 * 1000.0 / (now - t) / 1e6
        }
    }

    companion object {
        /** Connections per network. */
        const val CONNS = 4
        const val MIN_PIECE = 256L shl 10
        const val MAX_PIECE = 8L shl 20
        const val MIN_STEAL = 256L shl 10
        const val MAX_ATTEMPTS = 8
        const val MAX_FAILURES = 10
        /** Smaller files go over one network: a second one would not have time to help. */
        const val SMALL = 4L shl 20

        /** The first web link in shared text, or null. */
        fun findLink(text: String?): String? =
            text?.let { Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE).find(it)?.value?.trimEnd('.', ',', ')', ']', ';') }

        /** The file's name: Content-Disposition, else the link's last path part, else "download"; safe for a file system. */
        fun fileName(disposition: String?, finalUrl: URL, asked: URL, mime: String?): String {
            var n: String? = null
            if (disposition != null) {
                Regex("""filename\*\s*=\s*(?:UTF-8|utf-8)''([^;]+)""").find(disposition)?.let {
                    n = runCatching { URLDecoder.decode(it.groupValues[1].trim(), "UTF-8") }.getOrNull()
                }
                if (n == null) Regex("""filename\s*=\s*"([^"]*)"""").find(disposition)?.let { n = it.groupValues[1] }
                if (n == null) Regex("""filename\s*=\s*([^;]+)""").find(disposition)?.let { n = it.groupValues[1].trim() }
            }
            if (n.isNullOrBlank()) n = lastPart(finalUrl) ?: lastPart(asked)
            var name = (n ?: "").substringAfterLast('/').substringAfterLast('\\')
                .replace(Regex("""[\u0000-\u001f:*?"<>|]"""), "_").trim().trimStart('.')
            if (name.isBlank()) name = "download"
            if (!name.contains('.') && mime != null) {
                android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { name += ".$it" }
            }
            if (name.length > 120) {
                val ext = name.substringAfterLast('.', "").take(10)
                name = name.take(110) + if (ext.isNotEmpty()) ".$ext" else ""
            }
            return name
        }

        private fun lastPart(u: URL): String? = u.path?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?.let { runCatching { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrDefault(it) }

        fun guessMime(name: String): String =
            android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"
    }
}
