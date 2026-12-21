package com.swonal.kiosk.ui.dialogs.summary

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class VsLastTimeTest {

    @Test
    fun `more volume than last time reads up, with the percent and a spoken form without the arrow`() {
        assertEquals(
            VsLastTime(VolumeTrend.UP, 6, "▲ 6% vs last time", "Up 6 percent compared with last time"),
            VsLastTime.of(10_600.0, 10_000.0)
        )
        assertEquals(VsLastTime(VolumeTrend.UP, 100, "▲ 100% vs last time", "Up 100 percent compared with last time"),
            VsLastTime.of(2_000.0, 1_000.0))
    }

    @Test
    fun `less volume than last time reads down`() {
        assertEquals(
            VsLastTime(VolumeTrend.DOWN, 12, "▼ 12% vs last time", "Down 12 percent compared with last time"),
            VsLastTime.of(8_800.0, 10_000.0)
        )
        assertEquals(VolumeTrend.DOWN to 99, VsLastTime.of(10.0, 1_000.0)!!.let { it.trend to it.percent })
    }

    @Test
    fun `the percent is rounded half up on its size, the same both ways`() {
        assertEquals(VolumeTrend.UP to 3, VsLastTime.of(1_025.0, 1_000.0)!!.let { it.trend to it.percent })
        assertEquals(VolumeTrend.DOWN to 3, VsLastTime.of(975.0, 1_000.0)!!.let { it.trend to it.percent })
        assertEquals(VolumeTrend.UP to 2, VsLastTime.of(1_024.9, 1_000.0)!!.let { it.trend to it.percent })
        assertEquals(VolumeTrend.DOWN to 2, VsLastTime.of(975.1, 1_000.0)!!.let { it.trend to it.percent })
        assertEquals(VolumeTrend.UP to 1, VsLastTime.of(1_005.0, 1_000.0)!!.let { it.trend to it.percent })
    }

    @Test
    fun `a change that rounds to 0 percent reads the same as last time`() {
        val same = VsLastTime(VolumeTrend.SAME, 0, "Same as last time", "Same as last time")
        assertEquals(same, VsLastTime.of(1_000.0, 1_000.0))
        assertEquals(same, VsLastTime.of(1_004.9, 1_000.0))
        assertEquals(same, VsLastTime.of(995.1, 1_000.0))
    }

    @Test
    fun `a rise past 999 percent reads 999 percent plus`() {
        assertEquals(
            VsLastTime(VolumeTrend.UP, 999, "▲ 999% vs last time", "Up 999 percent compared with last time"),
            VsLastTime.of(10_990.0, 1_000.0)
        )
        assertEquals(
            VsLastTime(VolumeTrend.UP, 1_000, "▲ 999%+ vs last time", "Up more than 999 percent compared with last time"),
            VsLastTime.of(11_000.0, 1_000.0)
        )
        assertEquals("▲ 999%+ vs last time", VsLastTime.of(20_000.0, 5.0)!!.text)
    }

    @Test
    fun `nothing to compare with`() {
        // No volume of the lifter's own this time: no chip, not a 100% drop.
        assertNull(VsLastTime.of(0.0, 1_000.0))
        assertNull(VsLastTime.of(1_000.0, 0.0))
        assertNull(VsLastTime.of(1_000.0, -5.0))
        assertNull(VsLastTime.of(-1.0, 1_000.0))
        assertNull(VsLastTime.of(Double.NaN, 1_000.0))
        assertNull(VsLastTime.of(1_000.0, Double.NaN))
        assertNull(VsLastTime.of(Double.POSITIVE_INFINITY, 1_000.0))
        assertNull(VsLastTime.of(1_000.0, Double.POSITIVE_INFINITY))
    }
}
