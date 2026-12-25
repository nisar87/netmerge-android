package dev.netmerge.android

import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.netmerge.android.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The app's screens: Home (start/stop, live speed per network), Ad blocking, Settings.
 * Tests start and stop merging with: adb shell am start -n dev.netmerge.android/.MainActivity --ez merge true|false
 * (and extras mtu, ondemand, limitmb, exclude, include, blocking).
 */
class MainActivity : ComponentActivity() {
    /** A start asked for by a test (or the tile) that still waits for the screen to be ready. */
    private val pending = mutableStateListOf<Intent>() // in order: a stop and a start sent together both count
    /** A tab asked for from outside ("home", "block", "settings"; used for screenshots). */
    private val tabRequest = mutableStateOf<String?>(null)
    /** A speed test asked for from outside (test scripts: --ez speedtest true; result in files/speedtest.json). */
    private val speedTest = mutableStateOf(false)
    private val checkUpdates = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Diagnostics.init(this)
        // a waiting crash report, or the log every few hours on Wi-Fi (test scripts: --ez senddiagnostics true sends now)
        Diagnostics.maybeSend(this, force = intent.getBooleanExtra("senddiagnostics", false))
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 3)
        if (savedInstanceState == null && intent.hasExtra("merge")) pending += Intent(intent)
        tabRequest.value = intent.getStringExtra("tab")
        dev.netmerge.android.ui.SettingsPage.request.value = intent.getStringExtra("settingspage") // limits, battery
        // screenshots (ci/screenshots.sh): the widget offer counts as answered
        if (intent.getBooleanExtra("nowidgetoffer", false)) getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("widgetOffered", true).apply()
        if (intent.getBooleanExtra("speedtest", false)) { tabRequest.value = "test"; speedTest.value = true }
        checkUpdates.value = intent.getBooleanExtra("checkupdates", false)
        if (savedInstanceState == null) downloadIntent(intent)
        setContent { NetMergeTheme { App(pending, tabRequest, speedTest, checkUpdates) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.hasExtra("merge")) pending += Intent(intent)
        intent.getStringExtra("tab")?.let { tabRequest.value = it }
        intent.getStringExtra("settingspage")?.let { dev.netmerge.android.ui.SettingsPage.request.value = it }
        if (intent.getBooleanExtra("nowidgetoffer", false)) getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("widgetOffered", true).apply()
        if (intent.getBooleanExtra("speedtest", false)) { tabRequest.value = "test"; speedTest.value = true }
        if (intent.getBooleanExtra("checkupdates", false)) checkUpdates.value = true
        if (intent.getBooleanExtra("senddiagnostics", false)) Diagnostics.maybeSend(this, force = true)
        downloadIntent(intent)
    }

    /**
     * A link shared to "Download with NetMerge" (or a finished download's notification tapped): starts a fast download
     * and shows it on the Speed tab. Tests: am start -a android.intent.action.SEND -t text/plain
     * --es android.intent.extra.TEXT <link> -n dev.netmerge.android/.ShareDownload [--ez wifionly true]
     * [--ei slowmobilekbps 8000: mobile data held slow, to check the end].
     */
    private fun downloadIntent(intent: Intent) {
        intent.getStringExtra(EXTRA_OPEN_DOWNLOAD)?.let { u ->
            intent.removeExtra(EXTRA_OPEN_DOWNLOAD)
            FastDownloads.open(this, android.net.Uri.parse(u), intent.getStringExtra(EXTRA_OPEN_MIME) ?: "")
            return
        }
        if (intent.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        intent.action = null // not again when the screen is made anew
        val link = FastDownload.findLink(text)
        if (link == null) {
            EventLog.add(this, "ui: something without a link was shared to download")
            android.widget.Toast.makeText(this, getString(R.string.main_share_no_link), android.widget.Toast.LENGTH_LONG).show()
            return
        }
        EventLog.add(this, "ui: a link was shared to download")
        tabRequest.value = "test"
        if (FastDownloads.state.value.running) android.widget.Toast.makeText(this, getString(R.string.main_download_running), android.widget.Toast.LENGTH_LONG).show()
        else FastDownloads.start(this, link, intent.getBooleanExtra("wifionly", false), intent.getIntExtra("slowmobilekbps", 0))
    }

    companion object {
        const val EXTRA_OPEN_DOWNLOAD = "dev.netmerge.android.OPEN_DOWNLOAD"
        const val EXTRA_OPEN_MIME = "dev.netmerge.android.OPEN_MIME"
    }
}

private enum class Tab(@androidx.annotation.StringRes val label: Int, val icon: ImageVector) {
    Home(R.string.tab_home, Icons.Rounded.Home), Test(R.string.tab_speed, Icons.Rounded.Speed),
    Block(R.string.tab_blocking, Icons.Rounded.Shield), Settings(R.string.tab_settings, Icons.Rounded.Settings)
}

@Composable
private fun App(pending: SnapshotStateList<Intent>, tabRequest: MutableState<String?>, speedTest: MutableState<Boolean>, checkUpdates: MutableState<Boolean>) {
    val ctx = LocalContext.current
    val reader = remember { LiveReader(ctx) }
    var live by remember { mutableStateOf(Live()) }
    var tab by remember { mutableStateOf(Tab.Home) }
    var appsOpen by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf(false) }
    var startExtras by remember { mutableStateOf<Intent?>(null) }
    // why the last start did not happen (permission refused, no answer from the service), shown on Home until the
    // next start: before, these were only written to the log and the switch just went back off
    var notice by remember { mutableStateOf<String?>(null) }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                live = withContext(Dispatchers.Default) { reader.read() }
                if (live.running) starting = false
                delay(1000)
            }
        }
    }
    LaunchedEffect(starting) {
        if (starting) {
            delay(30_000)
            if (starting) {
                EventLog.add(ctx, "ui: merging did not come up within 30 s${MergeVpnService.problem?.let { ": $it" } ?: ""}")
                notice = MergeVpnService.problem ?: ctx.getString(R.string.main_notice_no_start)
            }
            starting = false
        }
    }

    fun service(extras: Intent?) = Intent(ctx, MergeVpnService::class.java).apply {
        extras?.extras?.let { putExtras(it) }
        removeExtra("merge")
    }
    fun launch(extras: Intent?) {
        if (ctx.logged("start the merging service") { ctx.startForegroundService(service(extras)) } != null) starting = true
        else notice = ctx.getString(R.string.main_notice_service_failed)
    }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        EventLog.add(ctx, "ui: VPN permission ${if (r.resultCode == android.app.Activity.RESULT_OK) "given" else "refused"}")
        if (r.resultCode == android.app.Activity.RESULT_OK) launch(startExtras)
        else notice = ctx.getString(R.string.main_notice_vpn_refused)
    }
    fun start(extras: Intent?) {
        startExtras = extras
        notice = null
        val ask = ctx.logged("check the VPN permission") { VpnService.prepare(ctx) }
        EventLog.add(ctx, "ui: merge on asked${if (extras != null) " (from outside)" else ""}${if (ask != null) ", Android asks for the VPN permission" else ""}")
        if (ask != null) {
            if (ctx.logged("ask for the VPN permission") { consent.launch(ask) } == null)
                notice = ctx.getString(R.string.main_notice_vpn_not_shown)
        } else launch(extras)
    }
    fun stop() {
        EventLog.add(ctx, "ui: merge off asked")
        ctx.logged("stop the merging service") { ctx.startService(Intent(ctx, MergeVpnService::class.java).setAction(MergeVpnService.ACTION_STOP)) }
        starting = false
    }
    // a start or stop asked for from outside (tests, the quick settings tile)
    LaunchedEffect(pending.size) {
        while (pending.isNotEmpty()) {
            val i = pending.removeAt(0)
            if (i.getBooleanExtra("merge", false)) start(i) else stop()
        }
    }

    LaunchedEffect(tabRequest.value) {
        when (tabRequest.value) { "home" -> tab = Tab.Home; "test" -> tab = Tab.Test; "block" -> tab = Tab.Block; "settings" -> tab = Tab.Settings }
        tabRequest.value = null
    }
    // a newer version: checked by itself at most once a day (tests: --ez checkupdates true, result in files/updates.json)
    LaunchedEffect(checkUpdates.value) {
        if (!Updates.checkedToday(ctx) || checkUpdates.value) withContext(Dispatchers.IO) { UpdateState.run(ctx) }
        checkUpdates.value = false
    }
    LaunchedEffect(speedTest.value) {
        if (speedTest.value) { speedTest.value = false; runSpeedTest(ctx) }
    }
    // the first start shows a short welcome (tests skip it: they start with an extra)
    val prefs = remember { ctx.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE) }
    var welcomed by remember { mutableStateOf(prefs.getBoolean("welcomed", false)) }
    if (!welcomed && pending.isEmpty() && tabRequest.value == null) {
        Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = MaterialTheme.colorScheme.background) {
            WelcomeScreen { prefs.edit().putBoolean("welcomed", true).apply(); welcomed = true }
        }
        return
    }
    if (!welcomed) { prefs.edit().putBoolean("welcomed", true).apply(); welcomed = true }
    // offer the home-screen widget once: right after the welcome, or at the first open after the update that brought
    // it (not in tests: they open the app with extras); only where the launcher can add one from here
    var offerWidget by remember {
        mutableStateOf(!prefs.getBoolean("widgetOffered", false) && pending.isEmpty() && tabRequest.value == null &&
            MergeWidget.canPin(ctx) && !MergeWidget.placed(ctx))
    }
    if (offerWidget) {
        fun done(add: Boolean) {
            prefs.edit().putBoolean("widgetOffered", true).apply(); offerWidget = false
            EventLog.add(ctx, "ui: widget offered, ${if (add) "add" else "not now"}")
            if (add) MergeWidget.pin(ctx)
        }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { done(false) },
            title = { Text(androidx.compose.ui.res.stringResource(R.string.widget_offer_title)) },
            text = { Text(androidx.compose.ui.res.stringResource(R.string.widget_offer_text)) },
            confirmButton = { androidx.compose.material3.TextButton(onClick = { done(true) }) { Text(androidx.compose.ui.res.stringResource(R.string.widget_offer_add)) } },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { done(false) }) { Text(androidx.compose.ui.res.stringResource(R.string.widget_offer_later)) } },
        )
    }
    BackHandler(enabled = appsOpen) { appsOpen = false }
    Scaffold(
        bottomBar = {
            // the tab names stay whole with a large font: their size grows at most 10% (they were cut to
            // "Blockin" and "Setting" at 130%); the icons say the rest
            val d = androidx.compose.ui.platform.LocalDensity.current
            if (!appsOpen) androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, minOf(d.fontScale, 1.1f)),
            ) {
                NavigationBar {
                    for (t in Tab.entries) NavigationBarItem(
                        selected = tab == t, onClick = { tab = t },
                        icon = { Icon(t.icon, null) }, label = { Text(androidx.compose.ui.res.stringResource(t.label), maxLines = 1, softWrap = false) },
                    )
                }
            }
        },
    ) { pad ->
        Box(Modifier.padding(pad).consumeWindowInsets(pad).statusBarsPadding()) {
            if (appsOpen) {
                AppsScreen(onBack = { appsOpen = false })
            } else {
                AnimatedContent(tab, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "tab") { t ->
                    when (t) {
                        Tab.Home -> HomeScreen(live, starting, notice, onOpenTest = { tab = Tab.Test }) { if (live.running || live.paused) stop() else start(null) }
                        Tab.Test -> SpeedTestScreen(live.running)
                        Tab.Block -> BlockingScreen(live)
                        Tab.Settings -> SettingsScreen(live, openApps = { appsOpen = true })
                    }
                }
            }
        }
    }
}
