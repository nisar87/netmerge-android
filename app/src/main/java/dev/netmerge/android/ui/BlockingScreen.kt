package dev.netmerge.android.ui

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.netmerge.android.R
import androidx.compose.ui.unit.dp
import dev.netmerge.android.Blocklists
import dev.netmerge.android.EventLog
import dev.netmerge.android.logged
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Downloading and loading the lists outlives the screen: with the screen's own scope, leaving it while "Update lists
 * now" was still downloading cancelled the step after the download, so the new lists were saved but never loaded
 * (seen in a report: the lists downloaded during a speed test, with no "blocking: on" line after them).
 */
private val listWork = CoroutineScope(SupervisorJob() + Dispatchers.IO)

@Composable
fun BlockingScreen(live: Live) {
    val ctx = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var on by remember { mutableStateOf(Blocklists.on(ctx)) }
    var packs by remember { mutableStateOf(Blocklists.packs.associate { it.id to Blocklists.packOn(ctx, it.id) }) }
    var allowed by remember { mutableStateOf(Blocklists.allowed(ctx)) }
    var updating by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }

    fun applyNow() = scope.launch {
        val n = withContext(Dispatchers.IO) { ctx.logged("load the block lists") { Blocklists.apply(ctx) } ?: 0 }
        note = if (on) ctx.resources.getQuantityString(R.plurals.blocking_sites_on_lists, n, "%,d".format(n)) else ctx.getString(R.string.blocking_off_note)
    }
    fun update(force: Boolean) {
        updating = true
        note = ctx.getString(R.string.blocking_downloading)
        val app = ctx.applicationContext
        listWork.launch {
            EventLog.add(app, "ui: block lists update asked (${if (force) "all lists, by hand" else "a list turned on"})")
            val ok = app.logged("download the block lists") { Blocklists.refresh(app, force) } ?: false
            val n = app.logged("load the block lists") { Blocklists.apply(app) } ?: 0
            withContext(Dispatchers.Main) {
                updating = false
                note = if (!ok && force) app.getString(R.string.blocking_download_failed)
                    else if (Blocklists.on(app)) app.resources.getQuantityString(R.plurals.blocking_sites_on_lists, n, "%,d".format(n)) else app.getString(R.string.blocking_off_note)
            }
        }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp)) {
        item {
            Text(stringResource(R.string.blocking_title), style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.blocking_intro),
                style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
            Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer)) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Shield, null, tint = if (on) Brand.Teal else scheme.outline, modifier = Modifier.size(36.dp))
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.blocking_switch), style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (!live.running) stringResource(R.string.blocking_starts_when_on)
                            else if (on) pluralText(R.plurals.blocking_blocked_of, live.asked.toQuantity(), "%,d".format(live.blocked), "%,d".format(live.asked))
                            else stringResource(R.string.blocking_switch_off),
                            style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = on, onCheckedChange = { on = it; Blocklists.setOn(ctx, it); applyNow() })
                }
            }
            Spacer(Modifier.height(20.dp))
            Text(stringResource(R.string.blocking_lists), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
        }
        items(Blocklists.packs) { p ->
            val checked = packs[p.id] == true
            Card(Modifier.fillMaxWidth().padding(bottom = 10.dp), shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer)) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(p.name), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(p.about), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                        val t = Blocklists.updated(ctx, p.id)
                        if (checked) Text(
                            if (t == 0L) stringResource(R.string.blocking_not_downloaded) else stringResource(R.string.blocking_updated, DateUtils.getRelativeTimeSpanString(t)),
                            style = MaterialTheme.typography.labelSmall, color = scheme.primary,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(checked = checked, enabled = on, onCheckedChange = {
                        Blocklists.setPack(ctx, p.id, it); packs = packs + (p.id to it)
                        if (it) update(false) else applyNow()
                    })
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledTonalButton(onClick = { update(true) }, enabled = on && !updating) {
                    Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.blocking_update_now))
                }
                Spacer(Modifier.width(12.dp))
                if (updating) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            }
            if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
            Spacer(Modifier.height(20.dp))
            Text(stringResource(R.string.blocking_recent), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.blocking_recent_hint), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            if (live.recent.isEmpty()) Text(if (live.running && on) stringResource(R.string.blocking_nothing_yet) else "—",
                style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        }
        items(live.recent.filter { it.first !in allowed }.take(30), key = { "r-" + it.first }) { (name, times) ->
            NameRow(name, pluralText(R.plurals.blocking_times, times, times), stringResource(R.string.blocking_allow)) {
                Blocklists.allow(ctx, name, true); allowed = Blocklists.allowed(ctx); applyNow()
            }
        }
        if (allowed.isNotEmpty()) {
            item {
                Spacer(Modifier.height(20.dp))
                Text(stringResource(R.string.blocking_allowed), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
            }
            items(allowed.sorted(), key = { "a-$it" }) { name ->
                NameRow(name, stringResource(R.string.blocking_never_blocked), stringResource(R.string.blocking_remove)) {
                    Blocklists.allow(ctx, name, false); allowed = Blocklists.allowed(ctx); applyNow()
                }
            }
        }
        item {
            Spacer(Modifier.height(20.dp))
            Text(
                stringResource(R.string.blocking_private_dns),
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
            )
        }
    }
}

/** A count for a plural's form: Android picks the form from an Int. */
private fun Long.toQuantity(): Int = if (this > Int.MAX_VALUE) Int.MAX_VALUE else toInt()

@Composable
private fun NameRow(name: String, detail: String, action: String, onAction: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            Text(detail, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
        }
        TextButton(onClick = onAction) { Text(action) }
    }
    HorizontalDivider(color = scheme.outlineVariant)
}
