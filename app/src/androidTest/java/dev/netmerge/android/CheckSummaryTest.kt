package dev.netmerge.android

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Settings > Check (beta.27): plain lines, one per network, without interface names or addresses; and the networks
 * the engine is told (beta.26), as JSON with IPv4/IPv6 per network.
 */
@RunWith(AndroidJUnit4::class)
class CheckSummaryTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var nets: DualNetworks

    @Before
    fun setUp() {
        nets = DualNetworks(ctx).also { it.start() }
    }

    @After
    fun tearDown() {
        nets.stop()
    }

    @Test
    fun checkShowsPlainLinesWithoutAddresses() {
        assertTrue(nets.report(), nets.awaitBoth(60_000))
        val s = nets.summary()
        Log.i(TAG, "summary:\n$s")
        val lines = s.lines()
        assertEquals("one line per network and the merging line: $s", 3, lines.size)
        assertTrue(s, lines[0].startsWith("Wi-Fi: "))
        assertTrue(s, lines[1].startsWith("Mobile data: "))
        assertTrue(s, lines[2] == "Merging is on" || lines[2] == "Merging is off")
        assertTrue("both networks work on the emulator: $s", lines[0].startsWith("Wi-Fi: works") && lines[1].startsWith("Mobile data: works"))
        assertFalse("an IPv4 address in: $s", Regex("""\b\d{1,3}(\.\d{1,3}){3}\b""").containsMatchIn(s))
        assertFalse("an IPv6 address in: $s", Regex("""[0-9a-fA-F]{1,4}::|::[0-9a-fA-F]{1,4}|([0-9a-fA-F]{1,4}:){3,}[0-9a-fA-F]{1,4}""").containsMatchIn(s))
        assertFalse("an interface name in: $s", Regex("""\b(wlan|rmnet|eth|radio|ccmni|tun|v4-)\d*\b""").containsMatchIn(s))
    }

    @Test
    fun engineIsToldBothNetworksWithIPv4() {
        assertTrue(nets.report(), nets.awaitBoth(60_000))
        val end = android.os.SystemClock.elapsedRealtime() + 20_000
        var a = JSONArray(nets.engineJson())
        while (a.length() < 2 && android.os.SystemClock.elapsedRealtime() < end) {
            android.os.SystemClock.sleep(500) // validation can come a moment after both are up
            a = JSONArray(nets.engineJson())
        }
        val names = (0 until a.length()).map { a.getJSONObject(it).getString("name") }.toSet()
        assertEquals(nets.engineJson(), setOf("wifi", "mobile"), names)
        for (i in 0 until a.length()) {
            val n = a.getJSONObject(i)
            assertTrue("the emulator's networks have IPv4: $n", n.getBoolean("v4"))
            assertTrue(n.toString(), n.getLong("handle") != 0L)
        }
    }
}
