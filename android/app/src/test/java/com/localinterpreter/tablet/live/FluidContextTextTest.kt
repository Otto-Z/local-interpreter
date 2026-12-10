package com.localinterpreter.tablet.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FluidContextTextTest {
    @Test
    fun keepsOnlyTheUnfinishedSentence() {
        assertEquals(
            "And when the price ceiling is below the equilibrium",
            FluidContextText.of("So the price goes up. And when the price ceiling is below the equilibrium "),
        )
        assertEquals(
            "然后需求曲线向右移动的时候价格会上升但是数量",
            FluidContextText.of("我们先看供给。然后需求曲线向右移动的时候价格会上升但是数量"),
        )
    }

    @Test
    fun shortTailTakesThePreviousSentenceToo() {
        assertEquals(
            "Today I want to look at price ceilings. A price",
            FluidContextText.of("Supply and demand. Today I want to look at price ceilings. A price"),
        )
        // 上一段刚好说完一句：整句都要。
        assertEquals("We saw a shortage.", FluidContextText.of("We saw a shortage."))
    }

    @Test
    fun capsLengthAtWordBoundaries() {
        val words = (1..40).joinToString(" ") { "word$it" }
        val out = FluidContextText.of(words)
        assertTrue(out.length <= FluidContextText.MAX_LATIN)
        assertTrue(out, out.startsWith("word"))
        assertTrue(out.endsWith("word40"))
        val han = "价格上限".repeat(30)
        assertEquals(FluidContextText.MAX_CJK, FluidContextText.of(han).length)
    }
}
