package dev.netmerge.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.netmerge.android.ui.LiveReader
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Calendar

/** The billing month's first day, and the mobile network's generation from Android's name for it. */
@RunWith(AndroidJUnit4::class)
class MonthlyLimitTest {
    private fun day(y: Int, m: Int, d: Int) = Calendar.getInstance().apply { clear(); set(y, m - 1, d) }

    @Test
    fun billingMonthStarts() {
        assertEquals("20261215", Usage.periodStart(15, day(2026, 12, 25)))
        assertEquals("20261115", Usage.periodStart(15, day(2026, 12, 14)))
        assertEquals("20261215", Usage.periodStart(15, day(2026, 12, 15)))
        assertEquals("20261201", Usage.periodStart(1, day(2026, 12, 1)))
        assertEquals("20251228", Usage.periodStart(28, day(2026, 1, 5)))  // across the year
        assertEquals("20260228", Usage.periodStart(31, day(2026, 3, 1)))  // day kept to 1-28
    }

    @Test
    fun generations() {
        assertEquals("5G", LiveReader.generation("NR"))
        assertEquals("4G", LiveReader.generation("LTE"))
        assertEquals("3G", LiveReader.generation("HSPA"))
        assertEquals("3G", LiveReader.generation("HSPA+"))
        assertEquals("2G", LiveReader.generation("EDGE"))
        assertEquals(null, LiveReader.generation(""))
        assertEquals(null, LiveReader.generation("something new"))
    }
}
