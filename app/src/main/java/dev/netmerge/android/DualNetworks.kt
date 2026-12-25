package dev.netmerge.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

const val TAG = "NetMergeSpike"

/**
 * Keeps Wi-Fi and mobile data up at the same time and lets a connection go out on either one.
 *
 * Android normally keeps only one network "in use": when Wi-Fi is connected, mobile data is torn down after a while.
 * Asking for a network with requestNetwork keeps it up for as long as the request stands. Each Network then gives
 * sockets bound to it (Network.socketFactory), which is what NetMerge does on Windows by binding to an adapter.
 */
class DualNetworks(context: Context, private val onChange: (() -> Unit)? = null) {
    enum class Kind(val transport: Int) { WIFI(NetworkCapabilities.TRANSPORT_WIFI), MOBILE(NetworkCapabilities.TRANSPORT_CELLULAR) }

    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val ctx = context.applicationContext
    private fun log(what: String) = EventLog.add(ctx, "net: $what")
    private val networks = ConcurrentHashMap<Kind, Network>()
    private val callbacks = ConcurrentHashMap<Kind, ConnectivityManager.NetworkCallback>()
    private val validated = ConcurrentHashMap<Kind, Boolean>() // Android checked that it reaches the internet
    private val blocked = ConcurrentHashMap<Kind, Boolean>() // Android said it blocks this app on it (data saver, ...)
    // For the log when a network is lost: since when it was up and its last signal strength. Seen on a phone: Wi-Fi
    // lost and back a second later every few minutes for hours (each time the open connections closed); these say
    // whether a weak signal, the screen going off or something else goes with it.
    private val upSince = ConcurrentHashMap<Kind, Long>()
    private val signal = ConcurrentHashMap<Kind, Int>()
    // Wi-Fi's band and standard ("5 GHz, Wi-Fi 6"): seen on a phone, Wi-Fi lost and back a second later every few
    // minutes with the screen off and a strong signal; a router moving the phone between bands would show here.
    private val band = ConcurrentHashMap<Kind, String>()

    /** stop() was called: nothing is asked for any more (a hold from the stats thread can come just after a stop). */
    @Volatile private var closed = false

    fun start() {
        for (kind in Kind.values()) hold(kind, true)
    }

    /** Whether Android is asked to keep this network up (requested) right now. */
    fun held(kind: Kind): Boolean = callbacks.containsKey(kind)

    /**
     * Asks Android to keep a network up (true) or lets it go (false). Letting mobile data go when merging has nothing
     * to gain saves battery: the phone then keeps only its normal network.
     */
    @Synchronized
    fun hold(kind: Kind, on: Boolean) {
        if (!on) {
            val cb = callbacks.remove(kind) ?: return
            ctx.logged("let go of $kind") { cm.unregisterNetworkCallback(cb) }
            validated.remove(kind)
            if (networks.remove(kind) != null) onChange?.invoke()
            log("$kind let go")
            return
        }
        if (callbacks.containsKey(kind) || closed) return
        run {
            val request = NetworkRequest.Builder()
                .addTransportType(kind.transport)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (callbacks[kind] !== this) return // released meanwhile
                    networks[kind] = network
                    upSince[kind] = SystemClock.elapsedRealtime()
                    signal.remove(kind)
                    band.remove(kind)
                    Log.i(TAG, "$kind available: ${describe(network)}")
                    log("$kind up (${cm.getLinkProperties(network)?.interfaceName ?: "?"})")
                    onChange?.invoke()
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (callbacks[kind] !== this) return // released meanwhile
                    val ok = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    if (networks[kind] == network && caps.signalStrength != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED) {
                        signal[kind] = caps.signalStrength
                    }
                    if (networks[kind] == network) wifiBand(caps)?.let { b ->
                        val before = band.put(kind, b)
                        if (before != b) log("$kind on $b${if (before != null) " (was $before)" else ""}")
                    }
                    if (networks[kind] == network && validated.put(kind, ok) != ok) {
                        Log.i(TAG, "$kind ${if (ok) "has internet" else "has no internet (not validated)"}")
                        log("$kind ${if (ok) "reaches the internet" else "does not reach the internet (Android's check failed)"}" +
                            (if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) ", sign-in page waiting" else "") +
                            ", ${caps.linkDownstreamBandwidthKbps / 1000} Mbps down by Android's estimate")
                        onChange?.invoke()
                    }
                }

                override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                    if (callbacks[kind] !== this) return // released meanwhile
                    if (networks[kind] == network) onChange?.invoke()
                }

                override fun onUnavailable() {
                    log("$kind not available")
                }

                override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                    if (callbacks[kind] !== this) return
                    this@DualNetworks.blocked[kind] = blocked
                    log("$kind ${if (blocked) "blocked by Android (data saver or background limits)" else "no longer blocked"}")
                }

                override fun onLost(network: Network) {
                    if (callbacks[kind] !== this) return // released meanwhile
                    val was = networks.remove(kind, network)
                    validated.remove(kind)
                    Log.i(TAG, "$kind lost")
                    log("$kind lost${if (was) lostDetails(kind) else " (an older one)"}")
                    onChange?.invoke()
                }
            }
            // registered before asking: Android may answer at once (on another thread) when the network is up
            callbacks[kind] = cb
            try {
                cm.requestNetwork(request, cb)
                log("$kind asked for")
            } catch (e: Exception) {
                // e.g. too many requests open: without this the network silently never comes
                callbacks.remove(kind)
                EventLog.error(ctx, "ask Android for $kind", e)
            }
        }
    }

    /** How long the lost network was up, its last signal strength, whether the screen was on and Doze, for the log. */
    private fun lostDetails(kind: Kind): String = runCatching {
        val up = upSince.remove(kind)?.let { "after ${(SystemClock.elapsedRealtime() - it) / 1000} s up" } ?: "after ? s up"
        val sig = signal.remove(kind)?.let { "last signal $it${if (kind == Kind.WIFI) " dBm" else ""}" } ?: "signal not said"
        val on = band.remove(kind)?.let { ", on ${it.substringBefore(',')}" } ?: ""
        val pm = ctx.getSystemService(android.os.PowerManager::class.java)
        val screen = pm?.isInteractive
        " ($up, $sig$on, screen ${if (screen == true) "on" else if (screen == false) "off" else "?"}${dozeState(pm)})"
    }.getOrElse { "" }

    /**
     * ", dozing" / ", light doze" / ", power saving" when the phone is in one of those, for the lost line: Wi-Fi was
     * lost every 6 to 10 minutes with the screen off, strong signal, same band each time (beta.19); this shows whether
     * that goes with Android's Doze windows.
     */
    private fun dozeState(pm: android.os.PowerManager?): String = runCatching {
        if (pm == null) return ""
        val parts = mutableListOf<String>()
        if (pm.isDeviceIdleMode) parts += "dozing"
        else if (android.os.Build.VERSION.SDK_INT >= 33 && pm.isDeviceLightIdleMode) parts += "light doze"
        if (pm.isPowerSaveMode) parts += "power saving"
        parts.joinToString("") { ", $it" }
    }.getOrDefault("")

    /** "5 GHz, Wi-Fi 6" from what Android says about a Wi-Fi network (no names or addresses), or null. */
    private fun wifiBand(caps: NetworkCapabilities): String? = runCatching {
        val info = caps.transportInfo as? android.net.wifi.WifiInfo ?: return null
        val ghz = bandName(info.frequency) ?: return null
        val std = if (android.os.Build.VERSION.SDK_INT >= 30) wifiStandardName(info.wifiStandard) else null
        if (std != null) "$ghz, $std" else ghz
    }.getOrNull()

    /**
     * Lets every network go. Synchronized with hold: a hold(true) from the stats thread running at the same time as a
     * stop (battery pause) could otherwise ask for mobile data again after the stop, and that request was never let
     * go (mobile data kept up with merging off).
     */
    @Synchronized
    fun stop() {
        closed = true
        callbacks.values.forEach { ctx.logged("let go of a network") { cm.unregisterNetworkCallback(it) } }
        callbacks.clear()
        networks.clear()
    }

    fun network(kind: Kind): Network? = networks[kind]

    /** Waits until both networks are up (true) or the time runs out (false). */
    fun awaitBoth(timeoutMs: Long): Boolean {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < end) {
            if (networks.size == Kind.values().size) return true
            SystemClock.sleep(200)
        }
        return networks.size == Kind.values().size
    }

    /**
     * For starting merging: returns as soon as both networks are up; after [graceMs], as soon as one of them reaches
     * the internet (the other joins by itself when it comes); at the latest after [timeoutMs]. A phone without
     * mobile data (no SIM, data off) used to wait the whole 15 s before merging began on Wi-Fi alone (seen on a
     * Galaxy A10 in Test Lab). Returns whether both were up.
     */
    fun awaitStart(graceMs: Long, timeoutMs: Long): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        while (true) {
            if (networks.size == Kind.values().size) return true
            val waited = SystemClock.elapsedRealtime() - t0
            if (waited >= timeoutMs) return false
            if (waited >= graceMs && Kind.values().any { usable(it) }) return false
            SystemClock.sleep(200)
        }
    }

    fun linkProperties(network: Network): LinkProperties? = cm.getLinkProperties(network)

    fun describe(network: Network): String {
        val lp = cm.getLinkProperties(network)
        return "${lp?.interfaceName} ${lp?.linkAddresses?.joinToString { it.address.hostAddress ?: "?" }}"
    }

    /** The networks for the engine: name, Android handle, and whether each reaches IPv4 / IPv6 addresses. */
    fun engineJson(): String = Kind.values().filter { usable(it) }.mapNotNull { kind ->
        val n = networks[kind] ?: return@mapNotNull null
        val lp = cm.getLinkProperties(n)
        val addrs = lp?.linkAddresses?.map { it.address } ?: emptyList()
        // IPv4 also through 464XLAT: mobile networks with IPv6 alone (common in the US and India) reach IPv4 addresses
        // through the phone's clat, which is not among the network's own addresses; Android names its NAT64 prefix.
        val xlat = android.os.Build.VERSION.SDK_INT >= 30 && lp?.nat64Prefix != null
        val v4 = addrs.any { it is java.net.Inet4Address } || xlat
        val v6 = addrs.any { it is java.net.Inet6Address && !it.isLinkLocalAddress && !it.isSiteLocalAddress && (it.address[0].toInt() and 0xfe) != 0xfc }
        """{"name":"${kind.name.lowercase()}","handle":${n.networkHandle},"v4":$v4,"v6":$v6}"""
    }.joinToString(",", "[", "]")

    /**
     * Whether merging should send connections to this network: it must reach the internet (Android validated it; a
     * hotel Wi-Fi waiting for its sign-in page or a router without internet does not). When no network is validated
     * (yet), all are used, so the phone is never left without a way out.
     */
    fun usable(kind: Kind): Boolean {
        if (networks[kind] == null) return false
        val anyValidated = networks.keys.any { validated[it] == true }
        return !anyValidated || validated[kind] == true
    }

    fun all(): List<Network> = networks.values.toList()

    /**
     * What Android says about a network now, for the log when a socket could not be bound to it (seen once in a speed
     * test on a Galaxy A7 2018: "Binding socket to network failed: EPERM" for all of Wi-Fi's 20 s, the next test a
     * moment later worked; the cause is not known yet).
     */
    fun stateOf(kind: Kind, network: Network): String = runCatching {
        val caps = cm.getNetworkCapabilities(network)
        "still the current one ${networks[kind] == network}, among Android's networks ${cm.allNetworks.contains(network)}, " +
            "validated ${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}, " +
            "blocked ${blocked[kind] ?: "not said"}, default network ${cm.activeNetwork == network}, VPN up ${vpnActive()}, " +
            "data saver ${cm.restrictBackgroundStatus}"
    }.getOrElse { "unknown (${it.javaClass.simpleName})" }

    fun vpnActive(): Boolean = cm.allNetworks.any {
        cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }

    data class Probe(val ok: Boolean, val status: Int, val ms: Long, val local: InetAddress?, val onNetwork: Boolean, val error: String?)

    /**
     * Opens one connection over the given network to a "generate 204" page, like NetMerge's health check, and checks
     * that the connection's own address belongs to that network (proof that it really left through it).
     */
    fun probe(network: Network, host: String = "connectivitycheck.gstatic.com", path: String = "/generate_204"): Probe {
        val t0 = SystemClock.elapsedRealtime()
        return try {
            network.socketFactory.createSocket().use { s ->
                s.soTimeout = 8000
                val addr = network.getByName(host)
                s.connect(InetSocketAddress(addr, 80), 8000)
                s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".toByteArray())
                val line = BufferedReader(InputStreamReader(s.getInputStream())).readLine() ?: ""
                val status = line.split(" ").getOrNull(1)?.toIntOrNull() ?: 0
                val local = s.localAddress
                val mine = linkProperties(network)?.linkAddresses?.any { it.address == local } == true
                Probe(status in 200..399, status, SystemClock.elapsedRealtime() - t0, local, mine, null)
            }
        } catch (e: Exception) {
            Probe(false, 0, SystemClock.elapsedRealtime() - t0, null, false, e.toString())
        }
    }

    /**
     * One plain line per network, for the screen ("Wi-Fi: works, answered in 42 ms"); the details (interface,
     * addresses, status) go to the phone's log only, never to NetMerge's log or the screen.
     */
    fun summary(): String = buildString {
        for (kind in Kind.values()) {
            val name = ctx.getString(if (kind == Kind.WIFI) R.string.net_wifi else R.string.net_mobile)
            val n = networks[kind]
            if (n == null) {
                appendLine(ctx.getString(R.string.check_not_connected, name))
                continue
            }
            val p = probe(n)
            appendLine(when {
                p.ok && p.onNetwork -> ctx.getString(R.string.check_works, name, p.ms)
                p.ok -> ctx.getString(R.string.check_other_network, name, p.ms)
                p.status > 0 -> ctx.getString(R.string.check_unexpected, name, p.status)
                else -> ctx.getString(R.string.check_no_internet, name)
            })
        }
        append(ctx.getString(if (vpnActive()) R.string.check_merging_on else R.string.check_merging_off))
    }.also { Log.i(TAG, it) }

    /** One line per network, with interface and addresses: for the phone's log (adb) only. */
    fun report(): String = buildString {
        for (kind in Kind.values()) {
            val n = networks[kind]
            if (n == null) {
                appendLine("$kind: not up")
                continue
            }
            val p = probe(n)
            appendLine("$kind: ${describe(n)} -> ${if (p.ok) "OK ${p.status}" else "FAILED ${p.error ?: p.status}"} in ${p.ms} ms, left from ${p.local?.hostAddress} (${if (p.onNetwork) "its own address" else "NOT its address"})")
        }
        append("VPN active: ${vpnActive()}")
    }.also { Log.i(TAG, it) }
}

/** The band of a Wi-Fi frequency in MHz: "2.4 GHz", "5 GHz", "6 GHz", "60 GHz", or null when not known. */
fun bandName(mhz: Int): String? = when (mhz) {
    in 2400..2500 -> "2.4 GHz"
    in 4900..5899 -> "5 GHz"
    in 5925..7125 -> "6 GHz"
    in 57000..71000 -> "60 GHz"
    else -> null
}

/** Android's Wi-Fi standard number as people know it ("Wi-Fi 6"), or null when not known. */
fun wifiStandardName(std: Int): String? = when (std) {
    1 -> "802.11a/b/g"
    4 -> "Wi-Fi 4"
    5 -> "Wi-Fi 5"
    6 -> "Wi-Fi 6"
    7 -> "802.11ad"
    8 -> "Wi-Fi 7"
    else -> null
}
