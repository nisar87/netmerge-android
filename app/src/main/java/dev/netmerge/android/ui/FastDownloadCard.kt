package dev.netmerge.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.netmerge.android.R
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.netmerge.android.DownloadService
import dev.netmerge.android.FastDownload
import dev.netmerge.android.FastDownloads

/**
 * Fast download on the Speed tab: paste a link (or share one to "Download with NetMerge" from any app) and the file
 * comes over Wi-Fi and mobile data at once, into Downloads. Shows the running download and the last one's result.
 */
@Composable
fun FastDownloadCard() {
    val ctx = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val s by FastDownloads.state
    var link by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    fun go() {
        val l = FastDownload.findLink(link.trim())
        if (l == null) { problem = ctx.getString(R.string.download_paste_link); return }
        problem = null
        if (FastDownloads.start(ctx, l)) link = ""
    }
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Download, null, tint = scheme.primary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.download_title), style = MaterialTheme.typography.titleMedium)
            }
            Text(
                stringResource(R.string.download_intro),
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp),
            )
            Spacer(Modifier.height(12.dp))
            if (s.running) {
                Text(s.name.ifEmpty { s.phase }, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(8.dp))
                if (s.percent >= 0) LinearProgressIndicator(progress = { s.percent / 100f },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)), drawStopIndicator = {})
                else LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)))
                Spacer(Modifier.height(8.dp))
                if (s.done > 0) {
                    Text(if (s.size > 0) stringResource(R.string.download_status_of, DownloadService.statusLine(ctx, s), DownloadService.sizeText(ctx, s.size))
                        else DownloadService.statusLine(ctx, s),
                        style = MaterialTheme.typography.bodyMedium.merge(Numbers))
                    Split(s)
                }
                s.note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp)) }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { FastDownloads.cancel(ctx) }) {
                    Icon(Icons.Rounded.Close, null); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.download_cancel))
                }
            } else {
            if (s.finished) {
                if (s.ok) {
                    Text(stringResource(R.string.download_done, s.name), style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val total = s.wifiBytes + s.mobileBytes
                    Text(DownloadService.resultLine(ctx, s),
                        style = MaterialTheme.typography.bodyMedium.merge(Numbers))
                    if (total > 0) Split(s)
                    s.note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp)) }
                    s.uri?.let { u ->
                        TextButton(onClick = { FastDownloads.open(ctx, u, s.mime) }) { Text(stringResource(R.string.download_open)) }
                    }
                } else if (!s.cancelled) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.ErrorOutline, null, tint = scheme.error, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(s.error ?: stringResource(R.string.download_failed_generic), style = MaterialTheme.typography.bodyMedium, color = scheme.error)
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            OutlinedTextField(
                value = link, onValueChange = { link = it; problem = null },
                label = { Text(stringResource(R.string.download_link_label)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                isError = problem != null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { go() }),
            )
            problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.error, modifier = Modifier.padding(top = 4.dp)) }
            Spacer(Modifier.height(8.dp))
            Button(onClick = { go() }, enabled = link.isNotBlank(), modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(Icons.Rounded.Download, null); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.download_button))
            }
            }
        }
    }
}

/** How Wi-Fi and mobile data shared the download: one bar, Wi-Fi's part and mobile data's part. */
@Composable
private fun Split(s: FastDownload.State) {
    val scheme = MaterialTheme.colorScheme
    val ctx = LocalContext.current
    val total = (s.wifiBytes + s.mobileBytes).coerceAtLeast(1)
    val wifi = s.wifiBytes.toFloat() / total
    Row(Modifier.padding(top = 6.dp).fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(scheme.surfaceContainerHighest)) {
        if (wifi > 0f) Box(Modifier.fillMaxHeight().weight(wifi).background(scheme.primary))
        if (wifi < 1f) Box(Modifier.fillMaxHeight().weight(1f - wifi).background(Brand.Amber))
    }
    Text(stringResource(R.string.download_split, DownloadService.sizeText(ctx, s.wifiBytes), DownloadService.sizeText(ctx, s.mobileBytes)),
        style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
}
