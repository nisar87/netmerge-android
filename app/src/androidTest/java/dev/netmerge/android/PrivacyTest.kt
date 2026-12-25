package dev.netmerge.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** NetMerge's log and reports never hold IP addresses (EventLog.scrub); other text is left as it is. */
@RunWith(AndroidJUnit4::class)
class PrivacyTest {
    @Test
    fun addressesAreMasked() {
        val cases = mapOf(
            "failed to connect to /142.250.1.1 (port 443) from /10.0.0.5 (port 4123) after 8000ms" to
                "failed to connect to /<ip> (port 443) from /<ip> (port 4123) after 8000ms",
            "engine dial tcp 1.2.3.4:443: i/o timeout" to "engine dial tcp <ip>:443: i/o timeout",
            "dial tcp [2001:db8::1]:443: connect: network is unreachable" to "dial tcp [<ip>]:443: connect: network is unreachable",
            "read udp [fe80::1%wlan0]:53" to "read udp [<ip>]:53",
            "to /2001:4860:4860:0:0:0:0:8888 x" to "to /<ip> x",
            "::ffff:192.168.1.1 here" to "<ip> here",
        )
        for ((given, want) in cases) assertEquals(given, want, EventLog.scrub(given))
    }

    @Test
    fun otherTextStays() {
        for (s in listOf(
            "at 12:30:45 ok",
            """stats {"nets":[{"name":"wifi","rx":123,"rtt":0.05}],"heapKB":2048}""",
            "app: process up, version 0.2.0-beta.27",
            "ERROR x at MergeVpnService.startMerging:123 < DualNetworks.onLost:9",
            "net: WIFI on 5 GHz, Wi-Fi 6",
            "2026-12-25T01:44:42.123Z started mtu=9000",
        )) assertEquals(s, s, EventLog.scrub(s))
    }
}
