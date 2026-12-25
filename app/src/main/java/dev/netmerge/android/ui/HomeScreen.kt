package dev.netmerge.android.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.netmerge.android.R
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun HomeScreen(live: Live, starting: Boolean, notice: String? = null, onOpenTest: () -> Unit = {}, onToggle: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val wifiColor = scheme.primary
    val mobileColor = scheme.secondary
    val on = live.running || starting || live.paused
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(16.dp))
        // title and switch side by side; one above the other when a large font leaves too little room (the title
        // broke as "NetM / erge" on a narrow screen with the font at 130%)
        val narrow = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp /
            androidx.compose.ui.platform.LocalDensity.current.fontScale < 330
        @Composable fun header(m: Modifier) = Column(m) {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium, maxLines = 1)
                Text(
                    when {
                        starting -> stringResource(R.string.home_status_starting)
                        live.paused -> stringResource(R.string.home_status_paused, live.battery, live.resumeAt)
                        live.running -> stringResource(R.string.home_status_running)
                        live.nets.all { it.connected } -> stringResource(R.string.home_status_ready)
                        live.nets.none { it.connected } -> stringResource(R.string.home_status_no_network)
                        // mobile data asleep while on Wi-Fi (most phones): merging wakes it
                        live.nets[0].connected && live.mobileDataOn -> stringResource(R.string.home_status_ready_wakes_mobile)
                        live.nets[0].connected -> stringResource(R.string.home_status_turn_on_mobile)
                        else -> stringResource(R.string.home_status_connect_wifi)
                    },
                    style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
                )
            }
        if (narrow) {
            header(Modifier.fillMaxWidth())
            Spacer(Modifier.height(10.dp))
            MergeSwitch(on, starting, live.paused, onToggle)
        } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            header(Modifier.weight(1f))
            MergeSwitch(on, starting, live.paused, onToggle)
        }
        // a speed test running: it measures each network outside merging (that is how it can test Wi-Fi and mobile
        // data alone), so the dial below does not count it; this card shows it here (the owner, on a Galaxy S25 Ultra:
        // "the main screen is still idle while the speed test runs")
        val test = SpeedTestRun.state.value
        if (test.running) {
            Spacer(Modifier.height(12.dp))
            Card(onClick = onOpenTest, shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = scheme.secondaryContainer)) {
                Column(Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Speed, null, tint = scheme.onSecondaryContainer)
                        Spacer(Modifier.width(10.dp))
                        Text(stringResource(R.string.home_speed_test_running, speedPhaseText(test.phase)), style = MaterialTheme.typography.titleSmall, color = scheme.onSecondaryContainer, modifier = Modifier.weight(1f))
                        if (test.now > 0) Text(stringResource(R.string.unit_mbps, speedText(test.now)), style = MaterialTheme.typography.titleSmall.merge(Numbers), color = scheme.onSecondaryContainer)
                    }
                    LinearProgressIndicator(progress = { test.progress }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(4.dp), drawStopIndicator = {})
                    Text(stringResource(R.string.home_speed_test_note),
                        style = MaterialTheme.typography.bodySmall, color = scheme.onSecondaryContainer, modifier = Modifier.padding(top = 6.dp))
                }
            }
        }
        // a newer version: download opens it in the browser, which installs it over this one
        val newer = dev.netmerge.android.UpdateState.newer.value
        if (newer != null && !dev.netmerge.android.UpdateState.dismissed.value) {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            Spacer(Modifier.height(12.dp))
            Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = scheme.primaryContainer)) {
                Column(Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.SystemUpdate, null, tint = scheme.onPrimaryContainer)
                        Spacer(Modifier.width(10.dp))
                        Text(stringResource(if (newer.beta) R.string.home_update_ready_beta else R.string.home_update_ready, newer.name),
                            style = MaterialTheme.typography.titleSmall, color = scheme.onPrimaryContainer)
                    }
                    Text(stringResource(R.string.home_update_note),
                        style = MaterialTheme.typography.bodySmall, color = scheme.onPrimaryContainer, modifier = Modifier.padding(top = 4.dp))
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { dev.netmerge.android.UpdateState.dismissed.value = true }) { Text(stringResource(R.string.home_update_later)) }
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = { dev.netmerge.android.Updates.download(ctx, newer) }) { Text(stringResource(R.string.home_update_download)) }
                    }
                }
            }
        }
        (notice ?: live.problem)?.let { msg ->
            Spacer(Modifier.height(12.dp))
            Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = scheme.errorContainer)) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.ErrorOutline, null, tint = scheme.onErrorContainer)
                    Spacer(Modifier.width(10.dp))
                    Text(msg, style = MaterialTheme.typography.bodyMedium, color = scheme.onErrorContainer)
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        // the dial: combined download, the inner ring split by what each network carries
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer)) {
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val max = gaugeMax(maxOf(live.peak, live.totalDown, 8.0))
                DialGauge(
                    mbps = if (live.running) live.totalDown else null, max = max,
                    segments = if (live.running) listOf(Segment(live.nets[0].part.toFloat(), wifiColor), Segment(live.nets[1].part.toFloat(), mobileColor)) else emptyList(),
                    needle = scheme.onSurface, modifier = Modifier.fillMaxWidth(0.92f),
                    description = if (live.running) stringResource(R.string.home_dial_description, speedText(live.totalDown),
                        (live.nets[0].part * 100).toInt(), (live.nets[1].part * 100).toInt())
                        else stringResource(R.string.home_dial_description_off),
                )
                // what the inner ring's colours mean
                if (live.running) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clearAndSetSemantics { }) {
                    for ((name, c) in listOf(stringResource(R.string.net_wifi) to wifiColor, stringResource(R.string.net_mobile) to mobileColor)) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(c))
                        Spacer(Modifier.width(6.dp))
                        Text(name, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                        Spacer(Modifier.width(14.dp))
                    }
                }
                Text(
                    when {
                        starting -> stringResource(R.string.home_dial_starting)
                        live.paused -> stringResource(R.string.home_dial_paused)
                        !live.running -> stringResource(R.string.home_dial_off)
                        live.totalMbps < 0.1 -> stringResource(R.string.home_dial_idle)
                        live.totalUp > live.totalDown -> stringResource(R.string.home_dial_uploading)
                        else -> stringResource(R.string.home_dial_downloading)
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(stringResource(R.string.home_dial_scale, max.toInt()), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                if (!on) {
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = onToggle, modifier = Modifier.fillMaxWidth(0.8f).height(52.dp)) {
                        Icon(Icons.Rounded.PowerSettingsNew, null); Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.home_start_merging), style = MaterialTheme.typography.titleMedium)
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
        Spacer(Modifier.height(12.dp))
        // the numbers, two to a row
        val ctx = LocalContext.current
        val tiles = listOf(
            Triple(Icons.Rounded.ArrowUpward, stringResource(R.string.home_tile_upload), (if (live.running) speedText(live.totalUp) else "—") to stringResource(R.string.home_tile_upload_caption)),
            Triple(Icons.Rounded.Speed, stringResource(R.string.home_tile_peak), (if (live.running) speedText(live.peak) else "—") to stringResource(R.string.home_tile_peak_caption)),
            Triple(Icons.Rounded.Download, stringResource(R.string.home_tile_downloaded), (if (live.running) mbText(ctx, live.sessionBytes) else "—") to stringResource(R.string.home_tile_downloaded_caption)),
            Triple(Icons.Rounded.Schedule, stringResource(R.string.home_tile_running), (if (live.running) durationText(ctx, live.runningSecs) else "—") to stringResource(R.string.home_tile_running_caption, live.nets.count { it.inMerge }, 2)),
            Triple(Icons.Rounded.DataUsage, stringResource(R.string.home_tile_mobile_today), mbText(ctx, live.mobileToday) to (if (!live.overLimit) stringResource(R.string.home_tile_mobile_today_caption)
                else if (live.overWhich == "monthly") stringResource(R.string.home_tile_monthly_limit_reached) else stringResource(R.string.home_tile_daily_limit_reached))),
            Triple(Icons.Rounded.Shield, stringResource(R.string.home_tile_blocked), (if (live.blockOn) "%,d".format(live.blockedToday) else stringResource(R.string.home_tile_blocked_off)) to stringResource(R.string.home_tile_blocked_caption)),
        )
        for (pair in tiles.chunked(2)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for ((icon, label, value) in pair) StatTile(icon, label, value.first, value.second, Modifier.weight(1f))
            }
            Spacer(Modifier.height(12.dp))
        }
        Text(stringResource(R.string.home_networks_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
        Text(stringResource(R.string.home_networks_subtitle), style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp))
        for (n in live.nets) {
            NetworkCard(n, live.running, n.name == "mobile" && live.mobileDataOn, live.netHistory[n.name] ?: emptyList(),
                if (n.name == "wifi") wifiColor else mobileColor,
                kind = if (n.name == "mobile") live.mobileKind else null, signal = if (n.name == "mobile") live.mobileSignal else -1)
            Spacer(Modifier.height(12.dp))
        }
        Spacer(Modifier.height(12.dp))
    }
}

fun durationText(ctx: android.content.Context, s: Long): String = when {
    s < 60 -> ctx.getString(R.string.duration_s, s)
    s < 3600 -> ctx.getString(R.string.duration_m_s, s / 60, s % 60)
    else -> ctx.getString(R.string.duration_h_m, s / 3600, s % 3600 / 60)
}

/** The merging switch, as on the desktop app: a pill with the state and a switch. */
@Composable
private fun MergeSwitch(on: Boolean, busy: Boolean, paused: Boolean, onToggle: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val starting = stringResource(R.string.home_switch_said_starting)
    val pausedSaid = stringResource(R.string.home_switch_said_paused)
    val onSaid = stringResource(R.string.home_switch_said_on)
    val offSaid = stringResource(R.string.home_switch_said_off)
    val stopLabel = stringResource(R.string.home_switch_action_stop)
    val startLabel = stringResource(R.string.home_switch_action_start)
    val bg by animateColorAsState(if (on && !paused) Brand.Teal.copy(alpha = 0.16f) else scheme.surfaceContainerHigh, tween(300), label = "pill")
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(bg).clickable(onClick = onToggle).padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp)
            // one item for TalkBack: what it is now and what a tap does
            .clearAndSetSemantics {
                contentDescription = when {
                    busy -> starting
                    paused -> pausedSaid
                    on -> onSaid
                    else -> offSaid
                }
                // TalkBack: "double-tap to stop merging"
                onClick(label = if (on) stopLabel else startLabel) { onToggle(); true }
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // paused (battery): the service still runs, so the switch stays on (a tap stops it), but nothing is merged
        Text(stringResource(if (busy) R.string.home_switch_starting else if (paused) R.string.home_switch_paused else if (on) R.string.home_switch_on else R.string.home_switch_off), style = MaterialTheme.typography.labelLarge,
            color = if (on && !paused) scheme.secondary else scheme.onSurfaceVariant)
        Spacer(Modifier.width(8.dp))
        Switch(checked = on, onCheckedChange = { onToggle() },
            colors = SwitchDefaults.colors(checkedTrackColor = scheme.secondary, checkedThumbColor = scheme.onSecondary))
    }
}

@Composable
private fun StatTile(icon: ImageVector, label: String, value: String, caption: String, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    Card(modifier, shape = RoundedCornerShape(18.dp), colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer)) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(label, style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(6.dp))
            Text(value, style = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace), maxLines = 1)
            Text(caption, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, lineHeight = 15.sp, maxLines = 2)
        }
    }
}

@Composable
private fun Sparkline(points: List<Double>, upPoints: List<Double>, modifier: Modifier, line: Color = MaterialTheme.colorScheme.primary) {
    Canvas(modifier) {
        if (points.size < 2) return@Canvas
        val max = maxOf(points.maxOrNull() ?: 0.0, upPoints.maxOrNull() ?: 0.0).coerceAtLeast(1.0)
        // upload: a thin amber line under the download's filled one
        if (upPoints.size >= 2) {
            val stepU = size.width / 59f
            val u0 = size.width - stepU * (upPoints.size - 1)
            val up = Path()
            upPoints.forEachIndexed { i, v ->
                val x = u0 + i * stepU
                val y = size.height - (v / max * size.height * 0.9).toFloat() - 2f
                if (i == 0) up.moveTo(x, y) else up.lineTo(x, y)
            }
            drawPath(up, Brand.Amber, style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round))
        }
        val stepX = size.width / 59f
        val x0 = size.width - stepX * (points.size - 1)
        val path = Path()
        points.forEachIndexed { i, v ->
            val x = x0 + i * stepX
            val y = size.height - (v / max * size.height * 0.9).toFloat() - 2f
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        val fillPath = Path().apply { addPath(path); lineTo(size.width, size.height); lineTo(x0, size.height); close() }
        drawPath(fillPath, Brush.verticalGradient(listOf(line.copy(alpha = 0.25f), Color.Transparent)))
        drawPath(path, line, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round))
    }
}

@Composable
private fun NetworkCard(n: NetLive, running: Boolean, onButAsleep: Boolean, history: List<Double>, color: Color, kind: String? = null, signal: Int = -1) {
    val scheme = MaterialTheme.colorScheme
    val part by animateFloatAsState(n.part.toFloat(), tween(700), label = "part")
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer),
    ) {
        Box(Modifier.fillMaxWidth().height(3.dp).background(if (n.connected) color else scheme.outlineVariant))
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(color.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                    if (n.name == "mobile" && signal >= 0) SignalBars(signal, color, scheme.onSurfaceVariant.copy(alpha = 0.3f))
                    else Icon(if (n.name == "wifi") Icons.Rounded.Wifi else Icons.Rounded.SignalCellularAlt, null, tint = color, modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(if (n.name == "wifi") R.string.net_wifi else R.string.net_mobile), style = MaterialTheme.typography.titleMedium)
                    if (n.name == "mobile" && n.connected && (kind != null || signal >= 0)) {
                        Text(listOfNotNull(kind, if (signal >= 0) stringResource(R.string.home_net_signal, signal) else null).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                }
                // grey states in onSurfaceVariant: outline is a border colour, and as text it was hard to read
                // (light #C3CAD4 or dark #3A414D on the card, well under 3:1)
                val (label, dot) = when {
                    !n.connected && onButAsleep -> stringResource(R.string.home_net_asleep) to scheme.onSurfaceVariant
                    !n.connected -> stringResource(R.string.home_net_not_connected) to scheme.error
                    !running -> stringResource(R.string.home_net_online) to color
                    !n.inMerge -> stringResource(R.string.home_net_not_in_use) to scheme.onSurfaceVariant
                    n.mbps < 0.1 -> stringResource(R.string.home_net_idle) to color
                    else -> stringResource(R.string.home_net_merging) to color
                }
                Row(Modifier.clip(RoundedCornerShape(50)).background(dot.copy(alpha = 0.12f)).padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(dot))
                    Spacer(Modifier.width(6.dp))
                    Text(label, style = MaterialTheme.typography.labelMedium, color = dot)
                }
            }
            if (!n.connected && onButAsleep) {
                Text(stringResource(R.string.home_net_asleep_note),
                    style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            }
            if (n.name == "mobile" && running && n.inMerge) {
                // the phone's top bar shows the main connection's sign (Wi-Fi): owners asked why 4G was missing there
                Text(stringResource(R.string.home_net_top_bar_note, kind ?: "4G"),
                    style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            }
            if (running && n.inMerge) {
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(speedText(n.down), style = MaterialTheme.typography.headlineMedium.copy(fontFamily = FontFamily.Monospace))
                    Text(" " + stringResource(R.string.unit_mbps_alone), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 4.dp))
                    Spacer(Modifier.weight(1f))
                    Icon(Icons.Rounded.ArrowUpward, stringResource(R.string.home_tile_upload), tint = scheme.onSurfaceVariant, modifier = Modifier.size(14.dp).padding(bottom = 2.dp))
                    Text(stringResource(R.string.unit_mbps, speedText(n.up)), style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = scheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 4.dp))
                }
                Spacer(Modifier.height(6.dp))
                Sparkline(history, emptyList(), Modifier.fillMaxWidth().height(44.dp), color)
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.home_net_share), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    Text(stringResource(R.string.percent, (n.part * 100).toInt()), style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace))
                }
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { part }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                    color = color, trackColor = scheme.surfaceVariant, drawStopIndicator = {},
                )
            }
        }
    }
}


/** Four bars, the first [level] of them filled (the mobile network's signal, 0-4). */
@Composable
private fun SignalBars(level: Int, on: Color, off: Color) {
    val said = stringResource(R.string.home_net_signal_said, level)
    Row(Modifier.size(20.dp).semantics { contentDescription = said },
        horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.Bottom) {
        for (i in 1..4) {
            Box(Modifier.width(3.5.dp).height((4 + 4 * i).dp).clip(RoundedCornerShape(1.dp)).background(if (i <= level) on else off))
        }
    }
}
