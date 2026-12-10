package com.localinterpreter.tablet.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslateQueueTest {
    private data class Job(val ids: List<Long>, val text: String)

    private fun job(id: Long, words: Int) = Job(listOf(id), (1..words).joinToString(" ") { "w$id" })

    private fun queue() = TranslateQueue<Job>(
        textOf = { it.text },
        merge = { a, b -> Job(a.ids + b.ids, a.text + " " + b.text) },
    )

    @Test
    fun countsWords() {
        assertEquals(6, TranslateQueue.words("Don't let them tell you, 2017."))
        assertEquals(3, TranslateQueue.words("今天天气很好"))
        assertEquals(2, TranslateQueue.words("用 GPU 跑"))
        assertEquals(0, TranslateQueue.words(" ,. "))
    }

    @Test
    fun keepsOneInFlightAndOneWaiting() {
        val q = queue()
        assertEquals(TranslateQueue.Offer.Queued, q.offerLive(job(1, 20)))
        val first = q.next(quietMs = 0)!!
        assertEquals(TranslateQueue.Kind.LIVE, first.kind)
        assertEquals(1, q.pending())
        assertEquals(TranslateQueue.Offer.Queued, q.offerLive(job(2, 25)))
        assertEquals(2, q.pending())
        // 第 3 句来了，第 2 句还在等，合起来 50 词 > 40：第 2 句改成待补译，只留第 3 句。
        val offer = q.offerLive(job(3, 25))
        assertTrue(offer is TranslateQueue.Offer.Skipped)
        assertEquals(listOf(2L), (offer as TranslateQueue.Offer.Skipped).skipped.ids)
        assertEquals(50, offer.combinedWords)
        assertEquals(2, q.pending())
        assertEquals(1, q.backfillCount())
        assertFalse(q.finish(first))
        // 实时句先于补译，即使已经很安静。
        val second = q.next(quietMs = Long.MAX_VALUE)!!
        assertEquals(listOf(3L), second.job.ids)
        assertEquals(TranslateQueue.Kind.LIVE, second.kind)
    }

    @Test
    fun mergesShortSentences() {
        val q = queue()
        q.offerLive(job(1, 30))
        val first = q.next(0)!!
        q.offerLive(job(2, 12))
        val offer = q.offerLive(job(3, 10))
        assertTrue(offer is TranslateQueue.Offer.Merged)
        assertEquals(22, (offer as TranslateQueue.Offer.Merged).words)
        // 合并后再来一句短的，还能继续合并（合计 ≤ 40）。
        assertTrue(q.offerLive(job(4, 18)) is TranslateQueue.Offer.Merged)
        // 再来就超了：合并好的那一整句去补译。
        val skipped = q.offerLive(job(5, 5))
        assertTrue(skipped is TranslateQueue.Offer.Skipped)
        assertEquals(listOf(2L, 3L, 4L), (skipped as TranslateQueue.Offer.Skipped).skipped.ids)
        q.finish(first)
        assertEquals(listOf(5L), q.next(0)!!.job.ids)
        assertEquals(1, q.pending())
        assertEquals(1, q.backfillCount())
    }

    @Test
    fun backfillWaitsForQuietAndGoesInOrder() {
        val q = queue()
        q.offerLive(job(1, 30))
        val a = q.next(0)!!
        q.offerLive(job(2, 30))
        q.offerLive(job(3, 30)) // 2 → 补译
        q.offerLive(job(4, 30)) // 3 → 补译
        q.finish(a)
        val b = q.next(0)!!
        assertEquals(listOf(4L), b.job.ids)
        q.finish(b)
        assertEquals(2, q.backfillCount())
        assertNull(q.next(quietMs = 1_999))
        val c = q.next(quietMs = 2_000)!!
        assertEquals(TranslateQueue.Kind.BACKFILL, c.kind)
        assertEquals(listOf(2L), c.job.ids)
        assertEquals(0, q.pending())
        assertFalse(q.liveBusy())
        assertTrue(q.tryCommit(c))
        assertFalse(q.finish(c))
        assertEquals(listOf(3L), q.next(Long.MAX_VALUE)!!.job.ids)
    }

    @Test
    fun liveSentenceInterruptsBackfill() {
        val q = queue()
        q.offerLive(job(1, 30))
        val a = q.next(0)!!
        q.offerLive(job(2, 30))
        q.offerLive(job(3, 30)) // 2 → 补译
        q.finish(a)
        val b = q.next(0)!!
        q.finish(b)
        val fill = q.next(5_000)!!
        assertEquals(TranslateQueue.Kind.BACKFILL, fill.kind)
        // 没有实时句在等时不取消。
        var cancels = 0
        assertFalse(q.cancelBackfillForLive { cancels++ })
        q.offerLive(job(4, 10))
        assertTrue(q.cancelBackfillForLive { cancels++ })
        assertFalse(q.cancelBackfillForLive { cancels++ })
        assertEquals(1, cancels)
        assertFalse(q.tryCommit(fill))
        assertTrue(q.finish(fill))
        // 放回队首，下次需要的空闲时间翻倍。
        assertEquals(1, q.backfillCount())
        assertEquals(4_000L, q.backfillIdleMs())
        val live = q.next(0)!!
        assertEquals(listOf(4L), live.job.ids)
        q.finish(live)
        assertNull(q.next(3_999))
        val again = q.next(4_000)!!
        assertEquals(listOf(2L), again.job.ids)
        assertTrue(q.tryCommit(again))
        // 已经提交的结果不再取消。
        q.offerLive(job(5, 10))
        assertFalse(q.cancelBackfillForLive { cancels++ })
        assertFalse(q.finish(again))
        assertEquals(2_000L, q.backfillIdleMs())
        assertEquals(0, q.backfillCount())
    }

    @Test
    fun idleBackoffIsCapped() {
        val q = queue()
        q.offerLive(job(1, 30))
        val a = q.next(0)!!
        q.offerLive(job(2, 30))
        q.offerLive(job(3, 30))
        q.finish(a)
        q.finish(q.next(0)!!)
        repeat(4) {
            val fill = q.next(Long.MAX_VALUE)!!
            q.offerLive(job(10L + it, 5))
            assertTrue(q.cancelBackfillForLive {})
            assertTrue(q.finish(fill))
            q.finish(q.next(0)!!)
        }
        assertEquals(TranslateQueue.BACKFILL_IDLE_MAX_MS, q.backfillIdleMs())
    }

    @Test
    fun manualJobsAreNeverSkipped() {
        val q = queue()
        q.offerManual(job(1, 30))
        q.offerManual(job(2, 30))
        q.offerManual(job(3, 30))
        assertEquals(3, q.pending())
        val got = generateSequence { q.next(0)?.also { q.finish(it) } }.map { it.job.ids.single() }.toList()
        assertEquals(listOf(1L, 2L, 3L), got)
        assertEquals(0, q.backfillCount())
    }

    @Test
    fun removesOldSessionBackfill() {
        val q = queue()
        q.offerLive(job(1, 30))
        val a = q.next(0)!!
        q.offerLive(job(2, 30))
        q.offerLive(job(3, 30))
        q.offerLive(job(4, 30))
        q.finish(a)
        assertEquals(2, q.backfillCount())
        val removed = q.removeBackfill { it.ids.single() == 2L }
        assertEquals(listOf(2L), removed.map { it.ids.single() })
        assertEquals(1, q.backfillCount())
    }
}
