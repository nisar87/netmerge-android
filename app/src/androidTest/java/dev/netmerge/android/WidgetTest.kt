package dev.netmerge.android

import android.content.res.Configuration
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The home-screen widget: both layouts inflate (as the launcher would) in each state, also at a large font size. */
@RunWith(AndroidJUnit4::class)
class WidgetTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    private fun withState(running: Boolean, active: Boolean, paused: Boolean, block: () -> Unit) {
        val r = MergeVpnService.running; val a = MergeVpnService.activeNow; val p = MergeVpnService.batteryPaused
        MergeVpnService.running = running; MergeVpnService.activeNow = active; MergeVpnService.batteryPaused = paused
        try { block() } finally {
            MergeVpnService.running = r; MergeVpnService.activeNow = a; MergeVpnService.batteryPaused = p
        }
    }

    private fun text(v: android.view.View, id: Int) = (v.findViewById<TextView>(id)).text.toString()

    private fun check(fontScale: Float) {
        val c = app.createConfigurationContext(Configuration(app.resources.configuration).apply { this.fontScale = fontScale })
        val cases = listOf(
            Triple(Triple(true, true, false), MergeWidget.State.ON, R.string.widget_status_on),
            Triple(Triple(false, false, false), MergeWidget.State.OFF, R.string.widget_status_off),
            Triple(Triple(false, true, true), MergeWidget.State.PAUSED, R.string.widget_status_paused),
            Triple(Triple(false, true, false), MergeWidget.State.STARTING, R.string.widget_status_starting),
        )
        for ((flags, state, status) in cases) withState(flags.first, flags.second, flags.third) {
            assertEquals(state, MergeWidget.state())
            if (state == MergeWidget.State.ON) MergeWidget.setNumbers(10_000_000.0, 70, 30)
            for (large in listOf(false, true)) {
                val rv = MergeWidget.build(c, large)
                lateinit var v: android.view.View
                InstrumentationRegistry.getInstrumentation().runOnMainSync { v = rv.apply(c, FrameLayout(c)) }
                val smallOn = !large && state == MergeWidget.State.ON // 2x1 while merging: speed, then each share
                if (smallOn) assertEquals("80.0 Mbps", text(v, R.id.widget_status).replace(',', '.'))
                else assertEquals("$state large=$large", c.getString(status), text(v, R.id.widget_status))
                val desc = v.findViewById<android.view.View>(R.id.widget_toggle).contentDescription.toString()
                assertEquals(c.getString(if (state == MergeWidget.State.OFF) R.string.widget_toggle_start else R.string.widget_toggle_stop), desc)
                assertTrue(text(v, R.id.widget_speed).isNotEmpty())
                if (state == MergeWidget.State.ON && large) assertEquals("80.0 Mbps", text(v, R.id.widget_speed).replace(',', '.'))
                if (smallOn) assertTrue(text(v, R.id.widget_speed).contains("70%"))
                if (smallOn) assertTrue(text(v, R.id.widget_share).contains("30%"))
                if (large) {
                    assertTrue(text(v, R.id.widget_today).isNotEmpty())
                    if (state == MergeWidget.State.ON) assertTrue(text(v, R.id.widget_share).contains("70%"))
                }
            }
        }
    }

    /** 1x1: the button and a short word or number, in every state, also at a large font size. */
    @Test fun tiny() {
        for (scale in listOf(1.0f, 2.0f)) {
            val c = app.createConfigurationContext(Configuration(app.resources.configuration).apply { fontScale = scale })
            for (flags in listOf(Triple(true, true, false), Triple(false, false, false), Triple(false, true, true), Triple(false, true, false))) {
                withState(flags.first, flags.second, flags.third) {
                    if (MergeWidget.state() == MergeWidget.State.ON) MergeWidget.setNumbers(10_000_000.0, 70, 30)
                    val rv = MergeWidget.build(c, MergeWidget.Size.TINY)
                    lateinit var v: android.view.View
                    InstrumentationRegistry.getInstrumentation().runOnMainSync { v = rv.apply(c, FrameLayout(c)) }
                    assertTrue(text(v, R.id.widget_speed).isNotEmpty())
                    if (MergeWidget.state() == MergeWidget.State.ON) assertEquals("80 Mbps", text(v, R.id.widget_speed))
                }
            }
        }
    }

    @Test fun layouts() = check(1.0f)

    @Test fun layoutsAtLargeFont() = check(2.0f)

    @Test fun bothSizes() {
        // Android 12+: one RemoteViews with all sizes; before, the one for the size given (every size has the button)
        val rv = MergeWidget.views(app, null)
        lateinit var v: android.view.View
        InstrumentationRegistry.getInstrumentation().runOnMainSync { v = rv.apply(app, FrameLayout(app)) }
        assertTrue(v.findViewById<android.view.View>(R.id.widget_toggle) != null)
    }
}
