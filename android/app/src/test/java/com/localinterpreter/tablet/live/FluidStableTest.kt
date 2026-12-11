package com.localinterpreter.tablet.live

import org.junit.Assert.assertEquals
import org.junit.Test

class FluidStableTest {
    @Test
    fun locksOnlyWhatTwoUpdatesAgreeOn() {
        val p = StablePrefix()
        assertEquals("", p.update("今天我想"))
        assertEquals("今天我想", p.update("今天我想看看"))
        // 省略号之后不锁。
        assertEquals("今天我想看看", p.update("今天我想看看当……时会发生什么"))
        assertEquals("今天我想看看当", p.update("今天我想看看当政府采取行动时会发生什么。"))
        // 句末标点不锁；锁定部分只增不减。
        assertEquals("今天我想看看当政府", p.update("今天我想看看当政府介入并做出决策时会发生什么。"))
        assertEquals("今天我想看看当政府介入", p.update("今天我想看看当政府介入"))
        p.reset()
        assertEquals("", p.stable)
    }

    @Test
    fun dropsSentenceEndAndWhitespace() {
        val p = StablePrefix()
        p.update("有人能给我举个例子吗？")
        assertEquals("有人能给我举个例子吗", p.update("有人能给我举个例子吗？"))
        val q = StablePrefix()
        q.update("Hello world. ")
        assertEquals("Hello world", q.update("Hello world. And"))
    }

    @Test
    fun latinNeverLocksHalfAWord() {
        val p = StablePrefix()
        p.update("Today I want to see")
        assertEquals("Today I want to", p.update("Today I want to sell it"))
        assertEquals("Today I want to sell it", p.update("Today I want to sell it"))
    }

    @Test
    fun commonPrefixKeepsSurrogatePairs() {
        assertEquals("a", StablePrefix.commonPrefix("a😀", "a😁"))
    }
}
