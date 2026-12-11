package com.localinterpreter.tablet.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FluidPacerTest {
    @Test
    fun startsAtThreeAndSlowsDownWhenTranslationGetsSlow() {
        val p = FluidPacer()
        assertEquals(3, p.step)
        assertNull(p.onTranslate(500, 0))
        // 平均越过 1000ms → 4 词。
        var t = 5_000L
        while (p.step == 3) {
            p.onTranslate(1200, t)
            t += 1_000
        }
        assertEquals(4, p.step)
        // 持续很慢 → 5 词。
        while (p.step == 4) {
            p.onTranslate(1800, t)
            t += 1_000
        }
        assertEquals(5, p.step)
        // 不会超过 5。
        repeat(20) { p.onTranslate(4000, t); t += 10_000 }
        assertEquals(5, p.step)
    }

    @Test
    fun changesAreRateLimitedAndHaveHysteresis() {
        val p = FluidPacer(minGapMs = 4_000)
        p.onTranslate(1000, 10_000)
        assertEquals(4, p.step)
        // 4 秒内不再变，哪怕已经很快了。
        repeat(10) { p.onTranslate(300, 11_000) }
        assertEquals(4, p.step)
        // 到时间以后回到 3。
        assertNotNull(p.onTranslate(300, 15_000))
        assertEquals(3, p.step)
        // 均值落在下调门槛和上调门槛之间（800~1000ms）时保持不动。
        val q = FluidPacer(minGapMs = 0)
        q.onTranslate(1100, 0)
        assertEquals(4, q.step)
        q.onTranslate(500, 1)
        assertEquals(920.0, q.emaMs, 0.001)
        assertEquals(4, q.step)
    }

    @Test
    fun lowFrequencyCapAloneDoesNotSlowDown() {
        // 频率上限压低但翻译跟得上：保持 3 词；上限只记下来写日志。
        val p = FluidPacer(minGapMs = 0)
        p.onCap(0.55f)
        assertNull(p.onTranslate(600, 0))
        assertEquals(3, p.step)
        assertEquals(0.55f, p.capRatio, 0.0001f)
        // 真慢下来才放慢，日志里带上频率上限。
        val change = p.onTranslate(2000, 1)
        assertEquals(4, p.step)
        assertTrue(change!!, change.contains("频率上限=55%"))
    }

    @Test
    fun expectedTimeDefaultsBeforeFirstMeasurement() {
        val p = FluidPacer()
        assertEquals(900L, p.expectedMs)
        p.onTranslate(600, 0)
        assertEquals(600L, p.expectedMs)
    }
}
