package dev.netmerge.android.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.netmerge.android.R
import androidx.compose.ui.unit.dp
import dev.netmerge.android.DualNetworks
import dev.netmerge.android.SpeedTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** The speed test, kept while the app runs (switching tabs does not lose it). */
object SpeedTestRun {
    val state = mutableStateOf(SpeedTest.State())
    val max = mutableStateOf(100.0)
}

/** Runs the test on a background thread; also writes files/speedtest.json for test scripts. */
suspend fun runSpeedTest(ctx: Context) = withContext(Dispatchers.IO) {
    if (SpeedTestRun.state.value.running) return@withContext
    SpeedTestRun.state.value = SpeedTest.State(running = true, phase = "Finding Wi-Fi and mobile data")
    dev.netmerge.android.EventLog.add(ctx, "speed test: begun (merging ${if (dev.netmerge.android.MergeVpnService.running) "on" else "off"})")
    SpeedTestRun.max.value = 100.0
    val n = DualNetworks(ctx)
    n.start()
    // Wi-Fi starts as soon as it is there; mobile data wakes meanwhile (many phones keep it asleep while on Wi-Fi:
    // 20 s or more on a Galaxy S26 Ultra) and is waited for only when its turn comes
    n.awaitStart(1_000, 10_000)
    val wifi = n.network(DualNetworks.Kind.WIFI)?.takeIf { n.usable(DualNetworks.Kind.WIFI) }
    var mobile: android.net.Network? = null
    try {
        if (wifi == null && !n.usable(DualNetworks.Kind.MOBILE) && n.network(DualNetworks.Kind.MOBILE) == null) {
            SpeedTestRun.state.value = SpeedTest.State(phase = "No network to test")
            dev.netmerge.android.EventLog.add(ctx, "speed test: no network to test")
            return@withContext
        }
        SpeedTest.onBindFailed = { net, why ->
            val kind = if (net == wifi) DualNetworks.Kind.WIFI else DualNetworks.Kind.MOBILE
            dev.netmerge.android.EventLog.add(ctx, "speed test: $kind could not be used ($why); ${n.stateOf(kind, net)}")
        }
        SpeedTest.run(wifi, {
            // mobile data switched off in the phone's settings (or no SIM): nothing to wait for
            val on = runCatching { LiveReader.mobileDataOn(ctx) }.getOrDefault(true)
            val until = android.os.SystemClock.elapsedRealtime() + if (on) 30_000 else 3_000
            while (!n.usable(DualNetworks.Kind.MOBILE) && !SpeedTest.stopped()) {
                val left = (until - android.os.SystemClock.elapsedRealtime()) / 1000
                if (left < 0) break
                SpeedTestRun.state.value = SpeedTestRun.state.value.copy(phase = "Waking mobile data… up to $left s", now = 0.0)
                Thread.sleep(250)
            }
            n.network(DualNetworks.Kind.MOBILE)?.takeIf { n.usable(DualNetworks.Kind.MOBILE) }.also { mobile = it }
        }) { s ->
            // the scale only grows during a test, so the needle does not jump when it changes
            val m = gaugeMax(maxOf(s.now, s.rows.maxOfOrNull { maxOf(it.down, it.up) } ?: 0.0))
            if (m > SpeedTestRun.max.value) SpeedTestRun.max.value = m
            SpeedTestRun.state.value = s
        }
    } finally {
        SpeedTest.onBindFailed = null
        n.stop()
    }
    if (mobile == null && wifi != null && !SpeedTest.stopped()) {
        // say why there is no merged result, rather than leaving it out
        val st = SpeedTestRun.state.value
        SpeedTestRun.state.value = st.copy(rows = st.rows + SpeedTest.Row("Mobile data", error = "did not come up: is it on?"))
    }
    val s = SpeedTestRun.state.value
    // stopped before any network finished: say so (it logged an empty "speed test: ; mobile data used 0 MB")
    dev.netmerge.android.EventLog.add(ctx, "speed test: " + (if (s.rows.isEmpty()) s.phase.ifEmpty { "no result" } else s.rows.joinToString("; ") {
        "${it.label} %.1f down %.1f up".format(it.down, it.up) + (it.error?.let { e -> " ($e)" } ?: "")
    }) + "; mobile data used %.0f MB".format(s.mobileMB) + (dev.netmerge.android.SpeedTest.lastError?.let { "; last error: ${it.take(150)}" } ?: ""))
    runCatching {
        val rows = JSONArray()
        for (r in s.rows) rows.put(JSONObject().put("label", r.label).put("down", r.down).put("up", r.up).put("error", r.error ?: ""))
        java.io.File(ctx.filesDir, "speedtest.json").writeText(
            JSONObject().put("done", s.done).put("rows", rows).put("mobileMB", s.mobileMB).put("at", System.currentTimeMillis()).toString())
    }
}

/*
 * SpeedTest keeps its phases, labels and errors in English: they are written to files/speedtest.json and NetMerge's
 * log, which test scripts read ("label":"Mobile data"). The screen shows them in the phone's language with these.
 */

/** A network's (or "Both together") label as the screen shows it. */
@Composable
fun speedLabelText(label: String): String = when (label) {
    "Wi-Fi" -> stringResource(R.string.net_wifi)
    "Mobile data" -> stringResource(R.string.net_mobile)
    "Both together" -> stringResource(R.string.speed_both)
    else -> label
}

/** A phase of the test (SpeedTest.State.phase) as the screen shows it. */
@Composable
fun speedPhaseText(phase: String): String {
    val waking = Regex("""Waking mobile data… up to (-?\d+) s""").matchEntire(phase)
    val step = Regex("""(.+): (download|upload)""").matchEntire(phase)
    return when {
        waking != null -> stringResource(R.string.speed_phase_waking_left, waking.groupValues[1].toInt())
        step != null -> stringResource(if (step.groupValues[2] == "download") R.string.speed_phase_download else R.string.speed_phase_upload,
            speedLabelText(step.groupValues[1]))
        else -> speedPhaseFixed(phase)
    }
}

@Composable
private fun speedPhaseFixed(phase: String): String {
    return when (phase) {
        "Finding Wi-Fi and mobile data" -> stringResource(R.string.speed_phase_finding)
        "No network to test" -> stringResource(R.string.speed_phase_no_network)
        "Waking mobile data" -> stringResource(R.string.speed_phase_waking)
        "Done" -> stringResource(R.string.speed_phase_done)
        "Stopped before a network finished" -> stringResource(R.string.speed_phase_stopped_none)
        "Stopped: results for the networks that finished" -> stringResource(R.string.speed_phase_stopped_some)
        else -> phase
    }
}

/** A result row's error (SpeedTest.Row.error) as the screen shows it; technical details (an error's name) stay. */
@Composable
private fun speedErrorText(e: String): String {
    if (e == "did not come up: is it on?") return stringResource(R.string.speed_error_mobile_not_up)
    val m = Regex("""(download|upload) failed: (.*)""", RegexOption.DOT_MATCHES_ALL).matchEntire(e)
    if (m == null) return e
    val w = m.groupValues[2]
    val code = Regex("""server answered (\d+)""").matchEntire(w)?.groupValues?.get(1)?.toIntOrNull()
    val why = when {
        w == "too slow to measure" -> stringResource(R.string.speed_error_too_slow)
        code != null -> stringResource(R.string.speed_error_server_code, code)
        else -> w
    }
    return stringResource(if (m.groupValues[1] == "download") R.string.speed_error_download_failed else R.string.speed_error_upload_failed, why)
}

@Composable
fun SpeedTestScreen(merging: Boolean) {
    val ctx = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val s by SpeedTestRun.state
    val max by SpeedTestRun.max
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(R.string.speed_title), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.fillMaxWidth())
        Text(
            stringResource(R.string.speed_intro, SpeedTest.CONNS),
            style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth(),
        )
        // a download running or just done is shown first (a shared link opens this tab); otherwise at the end
        val dl by dev.netmerge.android.FastDownloads.state
        val downloadFirst = dl.running || dl.finished
        if (downloadFirst) { Spacer(Modifier.height(12.dp)); FastDownloadCard() }
        Spacer(Modifier.height(12.dp))
        val color = if (s.upload) Brand.Amber else scheme.primary
        val shown = if (s.running) s.now else (s.rows.lastOrNull()?.down ?: 0.0)
        DialGauge(
            mbps = if (s.running || s.rows.isNotEmpty()) shown else null, max = max,
            segments = if (s.running || s.rows.isNotEmpty()) listOf(Segment(1f, color)) else emptyList(),
            needle = scheme.onSurface, modifier = Modifier.fillMaxWidth(0.9f),
            eyebrow = when {
                s.running && s.upload -> stringResource(R.string.speed_eyebrow_upload)
                s.running -> stringResource(R.string.speed_eyebrow_download)
                s.rows.isNotEmpty() -> when (s.rows.last().label) {
                    "Both together" -> stringResource(R.string.speed_eyebrow_merged)
                    "Mobile data" -> stringResource(R.string.speed_eyebrow_mobile)
                    else -> stringResource(R.string.speed_eyebrow_wifi)
                }
                else -> stringResource(R.string.speed_eyebrow_ready)
            },
            unit = stringResource(if (s.running && s.upload) R.string.dial_unit_up else R.string.dial_unit_down),
        )
        Spacer(Modifier.height(4.dp))
        if (s.running) {
            Text(speedPhaseText(s.phase), style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)), drawStopIndicator = {})
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = { SpeedTest.cancel() }) { Text(stringResource(R.string.speed_stop)) }
        } else {
            if (s.phase.isNotEmpty() && !s.done) Text(speedPhaseText(s.phase), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            Button(onClick = { scope.launch { runSpeedTest(ctx) } }, modifier = Modifier.heightIn(min = 52.dp).fillMaxWidth(0.85f)) {
                Icon(Icons.Rounded.Speed, null); Spacer(Modifier.width(8.dp))
                Text(stringResource(if (s.rows.isEmpty()) R.string.speed_start else R.string.speed_again), style = MaterialTheme.typography.titleMedium, maxLines = 1, softWrap = false)
            }
        }
        if (s.rows.isNotEmpty()) {
            Spacer(Modifier.height(20.dp))
            val top = s.rows.maxOf { maxOf(it.down, it.up) }.coerceAtLeast(1.0)
            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer)) {
                Column(Modifier.padding(16.dp)) {
                    for (r in s.rows) ResultRow(r, top)
                    val alone = s.rows.filter { it.label != "Both together" }
                    val both = s.rows.firstOrNull { it.label == "Both together" }
                    val best = alone.maxOfOrNull { it.down } ?: 0.0
                    if (both != null && best > 0) {
                        HorizontalDivider(color = scheme.outlineVariant, modifier = Modifier.padding(vertical = 10.dp))
                        val gain = (both.down / best - 1) * 100
                        Text(
                            if (gain >= 5) stringResource(R.string.speed_gain, "%.0f".format(gain))
                            else stringResource(R.string.speed_gain_little),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    if (s.mobileMB > 0) Text(stringResource(R.string.speed_mobile_used, "%.0f".format(s.mobileMB)),
                        style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                }
            }
        }
        if (merging) {
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.speed_merging_on_note),
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
        if (!downloadFirst) { Spacer(Modifier.height(20.dp)); FastDownloadCard() }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun ResultRow(r: SpeedTest.Row, top: Double) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.padding(vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                when (r.label) { "Wi-Fi" -> Icons.Rounded.Wifi; "Mobile data" -> Icons.Rounded.SignalCellularAlt; else -> Icons.Rounded.AllInclusive },
                null, tint = scheme.primary, modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(speedLabelText(r.label), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            if (r.error != null) Text(speedErrorText(r.error), style = MaterialTheme.typography.bodySmall, color = scheme.error)
        }
        Bar(Icons.Rounded.ArrowDownward, r.down, top, scheme.primary)
        Bar(Icons.Rounded.ArrowUpward, r.up, top, Brand.Amber)
    }
}

@Composable
private fun Bar(icon: androidx.compose.ui.graphics.vector.ImageVector, v: Double, top: Double, color: Color) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = color, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Box(Modifier.weight(1f).height(10.dp).clip(RoundedCornerShape(5.dp)).background(scheme.surfaceContainerHighest)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth((v / top).toFloat().coerceIn(0f, 1f)).clip(RoundedCornerShape(5.dp)).background(color))
        }
        Spacer(Modifier.width(10.dp))
        Text(stringResource(R.string.unit_mbps, speedText(v)), style = MaterialTheme.typography.bodyMedium.merge(Numbers), modifier = Modifier.widthIn(min = 84.dp))
    }
}
