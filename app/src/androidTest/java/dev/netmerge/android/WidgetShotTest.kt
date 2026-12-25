package dev.netmerge.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Pictures of the widget at its three sizes while merging, for the README (ci/screenshots.sh runs it with
 * -e shots 1; skipped otherwise). Saved to the app's files/shots folder.
 */
@RunWith(AndroidJUnit4::class)
class WidgetShotTest {
    @Test
    fun pictures() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("shots") == "1")
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        val out = File(c.getExternalFilesDir(null), "shots").apply { mkdirs() }
        val r = MergeVpnService.running; val a = MergeVpnService.activeNow
        MergeVpnService.running = true; MergeVpnService.activeNow = true
        try {
            MergeWidget.setNumbers(84_200_000.0 / 8, 62, 38)
            val d = c.resources.displayMetrics.density
            for ((size, wh) in listOf(MergeWidget.Size.TINY to (80 to 80), MergeWidget.Size.SMALL to (180 to 80), MergeWidget.Size.LARGE to (280 to 170))) {
                val rv = MergeWidget.build(c, size)
                val w = (wh.first * d).toInt(); val h = (wh.second * d).toInt()
                lateinit var bmp: Bitmap
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    val v = rv.apply(c, FrameLayout(c))
                    v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    v.layout(0, 0, w, h)
                    val pad = (12 * d).toInt()
                    bmp = Bitmap.createBitmap(w + 2 * pad, h + 2 * pad, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    canvas.drawColor(Color.parseColor("#FFDDE3EA")) // a plain home screen behind it
                    canvas.translate(pad.toFloat(), pad.toFloat())
                    v.draw(canvas)
                }
                File(out, "widget-${size.name.lowercase()}.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        } finally {
            MergeVpnService.running = r; MergeVpnService.activeNow = a
        }
    }
}
