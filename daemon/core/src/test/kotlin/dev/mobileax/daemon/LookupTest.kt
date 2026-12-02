package dev.mobileax.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LookupTest {
    /** A fake clock that [wake] advances by what it is asked to wait. */
    private class Clock {
        var t = 0L
        val waits = ArrayList<Long>()
        fun wake(ms: Long) { waits.add(ms); t += ms }
    }

    @Test fun foundAtOnceDoesNotWait() {
        val c = Clock()
        var calls = 0
        val r = Lookup.retry(1000, { c.t }, c::wake) { calls++; "node" }
        assertEquals("node", r)
        assertEquals(1, calls)
        assertEquals(emptyList<Long>(), c.waits)
    }

    @Test fun aLateNodeIsFoundOnALaterTry() {
        val c = Clock()
        var calls = 0
        val r = Lookup.retry(1000, { c.t }, c::wake) { if (++calls == 3) "node" else null }
        assertEquals("node", r)
        assertEquals(3, calls)
    }

    @Test fun neverFoundStopsAtTheBudget() {
        val c = Clock()
        var calls = 0
        val r = Lookup.retry(1000, { c.t }, c::wake) { calls++; null }
        assertNull(r)
        assertEquals(1000L, c.waits.sum())
        assertEquals(c.waits.size + 1, calls)          // one look after every wait
        assert(c.waits.all { it in 1..Lookup.STEP_MS }) { c.waits }
    }

    @Test fun aZeroBudgetLooksOnce() {
        val c = Clock()
        var calls = 0
        assertNull(Lookup.retry(0, { c.t }, c::wake) { calls++; null })
        assertEquals(1, calls)
    }

    @Test fun aWakeThatReturnsEarlyLooksAgainAtOnce() {
        // A screen change ends the wait early: the next look follows it.
        var t = 0L
        var calls = 0
        val r = Lookup.retry(1000, { t }, { t += 10 }) { if (++calls == 2) "node" else null }
        assertEquals("node", r)
        assertEquals(10L, t)
    }
}
