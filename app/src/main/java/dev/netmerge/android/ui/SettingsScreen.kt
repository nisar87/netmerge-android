package dev.netmerge.android.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.netmerge.android.R
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import dev.netmerge.android.DualNetworks
import dev.netmerge.android.Excluded
import dev.netmerge.android.MergeVpnService
import dev.netmerge.android.Settings
import dev.netmerge.android.logged
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(live: Live, openApps: () -> Unit) {
    val ctx = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var onDemand by remember { mutableStateOf(Settings.onDemand(ctx)) }
    var limit by remember { mutableStateOf(Settings.limitMB(ctx)) }
    var monthly by remember { mutableStateOf(Settings.monthlyGB(ctx)) }
    var billingDay by remember { mutableStateOf(Settings.billingDay(ctx)) }
    var excluded by remember { mutableStateOf(Excluded.get(ctx).size) }
    var check by remember { mutableStateOf("") }
    var batteryStop by remember { mutableStateOf(Settings.batteryStop(ctx)) }
    var batteryResume by remember { mutableStateOf(Settings.batteryResume(ctx)) }
    // a running (or paused) merge looks at the battery again at once
    fun batteryChanged() {
        if (live.running || live.paused) ctx.logged("tell merging the battery setting changed") {
            ctx.startService(Intent(ctx, MergeVpnService::class.java).setAction(MergeVpnService.ACTION_CHECK))
        }
    }
    LaunchedEffect(Unit) { excluded = Excluded.get(ctx).size }

    // two settings have a page of their own (chips to choose from); the main list stays short
    var page by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(SettingsPage.request.value) {
        SettingsPage.request.value?.let { page = it.takeIf { p -> p == "limits" || p == "battery" }; SettingsPage.request.value = null }
    }
    androidx.activity.compose.BackHandler(enabled = page != null) { page = null }

    if (page == "limits") { SubPage(stringResource(R.string.settings_limits), onBack = { page = null }) {
        Group {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.DataUsage, null, tint = scheme.primary)
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text(stringResource(R.string.settings_daily_limit), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.settings_daily_limit_detail, mbText(ctx, live.mobileToday)),
                            style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (l in Settings.limits) {
                        FilterChip(selected = limit == l, onClick = { limit = l; Settings.setLimitMB(ctx, l) },
                            label = { Text(limitText(l)) })
                    }
                }
            }
            HorizontalDivider(color = scheme.outlineVariant)
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.CalendarMonth, null, tint = scheme.primary)
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text(stringResource(R.string.settings_monthly_limit), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.settings_monthly_limit_detail, mbText(ctx, live.mobileMonth)),
                            style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (g in Settings.monthlyLimits) {
                        FilterChip(selected = monthly == g, onClick = { monthly = g; Settings.setMonthlyGB(ctx, g) },
                            label = { Text(if (g == 0) stringResource(R.string.settings_limit_none) else stringResource(R.string.unit_gb, g.toString())) })
                    }
                }
                if (monthly > 0) {
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.settings_billing_day, billingDay), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        val earlier = stringResource(R.string.settings_billing_day_earlier)
                        val later = stringResource(R.string.settings_billing_day_later)
                        TextButton(onClick = { billingDay = if (billingDay <= 1) 28 else billingDay - 1; Settings.setBillingDay(ctx, billingDay) },
                            modifier = Modifier.semantics { contentDescription = earlier }) { Text("−") }
                        TextButton(onClick = { billingDay = if (billingDay >= 28) 1 else billingDay + 1; Settings.setBillingDay(ctx, billingDay) },
                            modifier = Modifier.semantics { contentDescription = later }) { Text("+") }
                    }
                }
            }
        }
        Text(stringResource(R.string.settings_limits_note), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, top = 10.dp))
    }; return }

    if (page == "battery") { SubPage(stringResource(R.string.settings_section_battery), onBack = { page = null }) {
        Group {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.BatteryAlert, null, tint = scheme.primary)
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text(stringResource(R.string.settings_battery_stop), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.settings_battery_stop_detail),
                            style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (l in Settings.batteryStops) {
                        FilterChip(selected = batteryStop == l, onClick = {
                            batteryStop = l; Settings.setBatteryStop(ctx, l)
                            if (l != 0 && batteryResume < l + 5) { // the resume level must stay above the stop level
                                batteryResume = Settings.batteryResumes.first { it >= l + 5 }; Settings.setBatteryResume(ctx, batteryResume)
                            }
                            batteryChanged()
                        }, label = { Text(if (l == 0) stringResource(R.string.settings_battery_never) else stringResource(R.string.percent, l)) })
                    }
                }
            }
            if (batteryStop != 0) {
                HorizontalDivider(color = scheme.outlineVariant)
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.BatteryChargingFull, null, tint = scheme.primary)
                        Spacer(Modifier.width(14.dp))
                        Column {
                            Text(stringResource(R.string.settings_battery_resume), style = MaterialTheme.typography.titleSmall)
                            Text(if (live.paused) stringResource(R.string.settings_battery_paused_now, live.battery) else stringResource(R.string.settings_battery_resume_detail),
                                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (l in Settings.batteryResumes.filter { it >= batteryStop + 5 }) {
                            FilterChip(selected = batteryResume == l, onClick = {
                                batteryResume = l; Settings.setBatteryResume(ctx, l); batteryChanged()
                            }, label = { Text(stringResource(R.string.percent, l)) })
                        }
                    }
                }
            }
        }
    }; return }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        Text(stringResource(R.string.settings_title), style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))

        // 1. what merging may use of mobile data
        Section(stringResource(R.string.settings_section_mobile))
        Group {
            SwitchRow(Icons.Rounded.BatterySaver, stringResource(R.string.settings_on_demand),
                stringResource(R.string.settings_on_demand_detail),
                onDemand) { onDemand = it; Settings.setOnDemand(ctx, it) }
            HorizontalDivider(color = scheme.outlineVariant)
            var roaming by remember { mutableStateOf(Settings.roaming(ctx)) }
            SwitchRow(Icons.Rounded.TravelExplore, stringResource(R.string.settings_roaming),
                if (dev.netmerge.android.MergeVpnService.roamingNow) stringResource(R.string.settings_roaming_detail_now)
                else stringResource(R.string.settings_roaming_detail),
                roaming) { roaming = it; Settings.setRoaming(ctx, it) }
            HorizontalDivider(color = scheme.outlineVariant)
            NavRow(Icons.Rounded.DataUsage, stringResource(R.string.settings_limits),
                stringResource(R.string.settings_limits_summary,
                    limitText(limit),
                    if (monthly == 0) stringResource(R.string.settings_limit_none) else stringResource(R.string.unit_gb, monthly.toString()),
                    mbText(ctx, live.mobileToday))) { page = "limits" }
        }

        // 2. how merging runs
        Section(stringResource(R.string.settings_section_merging))
        Group {
            NavRow(Icons.Rounded.Apps, stringResource(R.string.apps_title),
                if (excluded == 0) stringResource(R.string.settings_apps_none) else pluralText(R.plurals.settings_apps_count, excluded, excluded),
                openApps)
            HorizontalDivider(color = scheme.outlineVariant)
            NavRow(Icons.Rounded.BatteryAlert, stringResource(R.string.settings_section_battery),
                if (batteryStop == 0) stringResource(R.string.settings_battery_summary_never)
                else stringResource(R.string.settings_battery_summary, batteryStop, batteryResume)) { page = "battery" }
            HorizontalDivider(color = scheme.outlineVariant)
            NavRow(Icons.Rounded.PowerSettingsNew, stringResource(R.string.settings_always_on),
                stringResource(R.string.settings_always_on_detail)) {
                ctx.logged("open Android's VPN settings") { ctx.startActivity(Intent(android.provider.Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            if (dev.netmerge.android.MergeWidget.canPin(ctx)) {
                HorizontalDivider(color = scheme.outlineVariant)
                NavRow(Icons.Rounded.Widgets, stringResource(R.string.settings_widget), stringResource(R.string.settings_widget_detail)) {
                    dev.netmerge.android.EventLog.add(ctx, "ui: add the widget from Settings")
                    dev.netmerge.android.MergeWidget.pin(ctx)
                }
            }
        }

        // 3. when something does not work
        Section(stringResource(R.string.settings_section_help))
        Group {
            val checking = stringResource(R.string.settings_checking)
            NavRow(Icons.Rounded.NetworkCheck, stringResource(R.string.settings_check),
                check.ifEmpty { stringResource(R.string.settings_check_detail) }) {
                check = checking
                scope.launch {
                    check = withContext(Dispatchers.IO) {
                        val n = DualNetworks(ctx); n.start(); n.awaitBoth(15_000); val r = n.summary(); n.report(); n.stop(); r
                    }
                }
            }
            HorizontalDivider(color = scheme.outlineVariant)
            var diag by remember { mutableStateOf(dev.netmerge.android.Diagnostics.enabled(ctx)) }
            val sent = dev.netmerge.android.Diagnostics.lastSent(ctx)
            SwitchRow(Icons.Rounded.BugReport, stringResource(R.string.settings_diagnostics),
                stringResource(R.string.settings_diagnostics_detail) +
                    if (diag && sent > 0) " " + stringResource(R.string.settings_diagnostics_last_sent, android.text.format.DateUtils.getRelativeTimeSpanString(sent)) else "",
                diag) { diag = it; dev.netmerge.android.Diagnostics.setEnabled(ctx, it) }
        }

        // 4. about
        Section(stringResource(R.string.settings_section_about))
        Group {
            val newer = dev.netmerge.android.UpdateState.newer.value
            NavRow(Icons.Rounded.SystemUpdate, if (newer != null) stringResource(R.string.settings_update_download, newer.name) else stringResource(R.string.settings_update_check),
                dev.netmerge.android.UpdateState.status.value ?: stringResource(R.string.settings_update_detail)) {
                if (newer != null) dev.netmerge.android.Updates.download(ctx, newer)
                else scope.launch(kotlinx.coroutines.Dispatchers.IO) { dev.netmerge.android.UpdateState.run(ctx) }
            }
            HorizontalDivider(color = scheme.outlineVariant)
            var howOpen by remember { mutableStateOf(false) }
            NavRow(Icons.Rounded.Info, stringResource(R.string.settings_how_it_works),
                if (howOpen) stringResource(R.string.settings_how_it_works_detail) else stringResource(R.string.settings_how_it_works_short)) { howOpen = !howOpen }
            HorizontalDivider(color = scheme.outlineVariant)
            NavRow(Icons.Rounded.Public, stringResource(R.string.settings_web), stringResource(R.string.settings_web_detail)) {
                openWeb(ctx, "https://nisarworks.com/products/netmerge-android/")
            }
            HorizontalDivider(color = scheme.outlineVariant)
            NavRow(Icons.Rounded.Apps, stringResource(R.string.settings_more), stringResource(R.string.settings_more_detail)) {
                openWeb(ctx, "https://nisarworks.com/")
            }
        }
        val v = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: ""
        Text(stringResource(R.string.settings_version, v), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        Spacer(Modifier.height(24.dp))
    }
}

/** A settings page asked for from outside (screenshots: --es settingspage limits). */
object SettingsPage { val request = mutableStateOf<String?>(null) }

@Composable
private fun limitText(l: Int): String =
    if (l == 0) stringResource(R.string.settings_limit_none)
    else if (l < 1000) stringResource(R.string.unit_mb, l.toString()) else stringResource(R.string.unit_gb, (l / 1000).toString())

/** A settings page of its own, with a back arrow (the phone's back gesture works too). */
@Composable
private fun SubPage(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.apps_back)) }
            Text(title, style = MaterialTheme.typography.titleLarge)
        }
        Column(Modifier.padding(horizontal = 20.dp), content = content)
    }
}

/** Opens a page in the phone's browser. */
private fun openWeb(ctx: android.content.Context, url: String) {
    runCatching {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 8.dp))
}

@Composable
private fun Group(content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer), content = content)
}

@Composable
private fun SwitchRow(icon: ImageVector, title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun NavRow(icon: ImageVector, title: String, detail: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private data class AppItem(val pkg: String, val label: String, val icon: Drawable?)

@Composable
fun AppsScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    var apps by remember { mutableStateOf<List<AppItem>?>(null) }
    var left by remember { mutableStateOf(Excluded.get(ctx)) }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) {
            val pm = ctx.packageManager
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.MATCH_ALL)
                .map { AppItem(it.activityInfo.packageName, it.loadLabel(pm).toString(), runCatching { it.loadIcon(pm) }.getOrNull()) }
                .filter { it.pkg != ctx.packageName }.distinctBy { it.pkg }.sortedBy { it.label.lowercase() }
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.apps_back)) }
            Text(stringResource(R.string.apps_title), style = MaterialTheme.typography.titleLarge)
        }
        Text(stringResource(R.string.apps_intro),
            style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp))
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(20.dp, 12.dp), singleLine = true,
            placeholder = { Text(stringResource(R.string.apps_search)) }, leadingIcon = { Icon(Icons.Rounded.Search, null) }, shape = RoundedCornerShape(16.dp))
        val list = apps
        if (list == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else {
            val shown = list.filter { query.isBlank() || it.label.contains(query, true) }.sortedByDescending { it.pkg in left }
            LazyColumn(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                items(shown, key = { it.pkg }) { a ->
                    val checked = a.pkg in left
                    Row(Modifier.fillMaxWidth().clickable {
                        Excluded.set(ctx, a.pkg, !checked); left = Excluded.get(ctx)
                    }.padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        val bmp = remember(a.pkg) { a.icon?.toBitmap(96, 96)?.asImageBitmap() }
                        if (bmp != null) Image(bmp, null, Modifier.size(40.dp)) else Spacer(Modifier.size(40.dp))
                        Spacer(Modifier.width(14.dp))
                        Text(a.label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        Checkbox(checked = checked, onCheckedChange = { Excluded.set(ctx, a.pkg, it); left = Excluded.get(ctx) })
                    }
                }
            }
        }
    }
}
