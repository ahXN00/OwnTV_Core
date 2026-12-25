package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SurfaceMoveWatchTest {

    /** Moves the surface at 0 and polls every 2.5 s from [firstPollMs]; returns the verdict of every poll. */
    private fun SurfaceMoveWatch.afterMove(drops: List<Long>, startMs: Long = 0L, firstPollMs: Long = 2_500L): List<Boolean> {
        surfaceMoved(startMs)
        return drops.mapIndexed { i, total -> poll(startMs + firstPollMs + i * 2_500L, total) }
    }

    @Test
    fun `frames still being dropped once the switch has settled ask for one hold`() {
        assertEquals(listOf(false, true), SurfaceMoveWatch().afterMove(listOf(39L, 67L)))
    }

    @Test
    fun `frames lost in the switch itself never count`() {
        assertFalse(SurfaceMoveWatch().afterMove(listOf(31L, 31L, 34L, 34L)).any { it })
    }

    @Test
    fun `a poll right after the move does not start the count`() {
        // The switch's own drops fall between the first two polls here.
        assertEquals(listOf(false, false, false), SurfaceMoveWatch().afterMove(listOf(0L, 31L, 31L), firstPollMs = 20L))
        assertEquals(listOf(false, false, true), SurfaceMoveWatch().afterMove(listOf(18L, 51L, 73L), firstPollMs = 20L))
    }

    @Test
    fun `drops on a channel whose surface never moved are not this watch's business`() {
        val w = SurfaceMoveWatch()
        assertFalse((0L..10L).any { w.poll(it * 2_500L, it * 100L) })
    }

    @Test
    fun `a move that settled clean is closed, later drops have another cause`() {
        assertFalse(SurfaceMoveWatch().afterMove(listOf(5L, 5L, 105L, 205L, 305L)).any { it })
    }

    @Test
    fun `one hold per move, even when the drops go on`() {
        assertEquals(1, SurfaceMoveWatch().afterMove(List(20) { it * 40L }).count { it })
    }

    @Test
    fun `a hold that did not help is not tried again on this channel`() {
        val w = SurfaceMoveWatch()
        assertTrue(w.afterMove(List(6) { it * 40L }).any { it })
        assertFalse(w.afterMove(List(6) { 1_000L + it * 40L }, startMs = 60_000L).any { it })
        w.reset()
        assertTrue(w.afterMove(List(6) { it * 40L }, startMs = 120_000L).any { it })
    }

    @Test
    fun `a hold that helped leaves the next move its own`() {
        val w = SurfaceMoveWatch()
        assertTrue(w.afterMove(listOf(39L, 67L, 70L, 70L)).any { it })
        assertTrue(w.afterMove(listOf(90L, 120L), startMs = 60_000L).any { it })
    }

    @Test
    fun `a counter that starts over restarts the count`() {
        assertEquals(listOf(false, false, false), SurfaceMoveWatch().afterMove(listOf(200L, 20L, 20L)))
    }
}
