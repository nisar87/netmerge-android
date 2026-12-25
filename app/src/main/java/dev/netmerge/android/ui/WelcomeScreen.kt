package dev.netmerge.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.foundation.clickable
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import dev.netmerge.android.R

/** Shown once, at the first start: what NetMerge does and what Android will ask. */
@Composable
fun WelcomeScreen(onDone: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.size(72.dp).clip(RoundedCornerShape(22.dp)).background(scheme.primary), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.CallMerge, null, tint = scheme.onPrimary, modifier = Modifier.size(40.dp))
        }
        Spacer(Modifier.height(24.dp))
        Text(stringResource(R.string.welcome_title), style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(24.dp))
        Point(Icons.Rounded.Speed, stringResource(R.string.welcome_faster), stringResource(R.string.welcome_faster_detail))
        Point(Icons.Rounded.Shield, stringResource(R.string.welcome_ads), stringResource(R.string.welcome_ads_detail))
        Point(Icons.Rounded.DataUsage, stringResource(R.string.welcome_control), stringResource(R.string.welcome_control_detail))
        Point(Icons.Rounded.VpnKey, stringResource(R.string.welcome_vpn), stringResource(R.string.welcome_vpn_detail))
        val ctx = androidx.compose.ui.platform.LocalContext.current
        var diag by remember { mutableStateOf(dev.netmerge.android.Diagnostics.enabled(ctx)) }
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable {
                diag = !diag; dev.netmerge.android.Diagnostics.setEnabled(ctx, diag)
            }.padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = diag, onCheckedChange = { diag = it; dev.netmerge.android.Diagnostics.setEnabled(ctx, it) })
            Spacer(Modifier.width(4.dp))
            Column {
                Text(stringResource(R.string.welcome_diagnostics), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.welcome_diagnostics_detail),
                    style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(20.dp))
        Button(onClick = onDone, modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(16.dp)) {
            Text(stringResource(R.string.welcome_start), style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun Point(icon: ImageVector, title: String, text: String) {
    Row(Modifier.padding(vertical = 10.dp)) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(26.dp))
        Spacer(Modifier.width(16.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
