package com.localinterpreter.tablet.live

import org.junit.Assert.assertEquals
import org.junit.Test

class TextOverlapTest {
    @Test
    fun stripsRepeatedEnglishWords() {
        assertEquals("Good." to 3, TextOverlap.strip("Even when the intention behind them is.", "Behind them is good."))
        assertEquals("Sides better off." to 2, TextOverlap.strip("That would have made both.", "made both sides better off."))
    }

    @Test
    fun matchesHalfWordsAtTheCut() {
        // 上文音频从词中间开始，只认出了后半截。
        assertEquals("Good." to 3, TextOverlap.strip("the intention behind them is.", "hind them is good."))
        assertEquals("Ceiling is below." to 1, TextOverlap.strip("And the key thing is that when there.", "the ceiling is below."))
        // 上文的词被认歪了，但最后一个词对得上。
        assertEquals("That when the ceiling." to 2, TextOverlap.strip("And the key thing to notice is.", "The is that when the ceiling."))
    }

    @Test
    fun keepsTextWithoutOverlap() {
        assertEquals("Supply curve and the demand curve." to 0, TextOverlap.strip("this little triangle between them.", "Supply curve and the demand curve."))
        assertEquals("Anything." to 0, TextOverlap.strip("", "Anything."))
        // 只有一个短词碰巧相同时不算重叠（is ≠ this）。
        assertEquals("is not allowed." to 0, TextOverlap.strip("the price of this.", "is not allowed."))
    }

    @Test
    fun stripsRepeatedChineseCharacters() {
        assertEquals("和价格上限" to 4, TextOverlap.strip("我们今天讲市场均衡。", "市场均衡和价格上限"))
        assertEquals("我们来看" to 0, TextOverlap.strip("价格上限。", "我们来看"))
    }

    @Test
    fun wholePieceCanBeOverlap() {
        assertEquals("" to 2, TextOverlap.strip("the intention is good.", "is good."))
    }
}
