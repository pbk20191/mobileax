package dev.mobileax.daemon

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShotDiffTest {
    private val w = 346
    private val h = 768
    private val t = ShotDiff.DEFAULT_TILE

    private fun frame(w: Int = this.w, h: Int = this.h, rowPix: Int = w, pad: Int = 0): IntArray {
        val px = IntArray(rowPix * h)
        for (y in 0 until h) for (x in 0 until rowPix) {
            px[y * rowPix + x] = if (x < w) (0xFF000000.toInt() or (x * 31 + y * 17)) else pad
        }
        return px
    }

    private fun paint(px: IntArray, rowPix: Int, x: Int, y: Int, pw: Int = 1, ph: Int = 1, color: Int = 0x12345678) {
        for (yy in y until y + ph) for (xx in x until x + pw) px[yy * rowPix + xx] = color
    }

    private fun verdict(change: (IntArray) -> Unit): ShotDiff.Verdict {
        val a = frame()
        val b = frame().also(change)
        return ShotDiff.decide(ShotDiff.hashes(b, w, w, h, t), ShotDiff.hashes(a, w, w, h, t), w, h, t)
    }

    private fun rects(v: ShotDiff.Verdict): List<List<Int>> =
        (v as ShotDiff.Verdict.Parts).rects.map { it.toList() }

    @Test fun sameFrameIsSame() {
        assertEquals(ShotDiff.Verdict.Same, verdict { })
    }

    @Test fun oneTileChangedIsOnePart() {
        assertEquals(listOf(listOf(32, 64, 64, 96)), rects(verdict { paint(it, w, 40, 70) }))
    }

    @Test fun twoDistantRegionsAreTwoParts() {
        val r = rects(verdict { paint(it, w, 5, 5); paint(it, w, 300, 700) })
        assertEquals(2, r.size)
        assertTrue(r.contains(listOf(0, 0, 32, 32)))
        assertTrue(r.contains(listOf(288, 672, 320, 704)))
    }

    @Test fun adjacentTilesAreOneRegion() {
        assertEquals(listOf(listOf(0, 0, 64, 64)), rects(verdict { paint(it, w, 31, 0); paint(it, w, 32, 32) }))
    }

    @Test fun fourRegionsIsFull() {
        val v = verdict {
            paint(it, w, 0, 0); paint(it, w, 200, 0); paint(it, w, 0, 400); paint(it, w, 200, 400)
        }
        assertEquals(ShotDiff.Verdict.Full, v)
    }

    @Test fun overHalfAreaIsFull() {
        assertEquals(ShotDiff.Verdict.Full, verdict { paint(it, w, 0, 0, w, h * 6 / 10) })
    }

    @Test fun noSinceIsFull() {
        val a = ShotDiff.hashes(frame(), w, w, h, t)
        assertEquals(ShotDiff.Verdict.Full, ShotDiff.decide(a, null, w, h, t))
    }

    @Test fun sizeMismatchIsFull() {
        val s = ShotDiff.base(w, h, t, ShotDiff.hashes(frame(), w, w, h, t))
        assertNull(ShotDiff.parseBase(s, 360, h, t))
        assertNull(ShotDiff.parseBase(s, w, h, 64))
    }

    @Test fun malformedSinceIsFull() {
        val good = ShotDiff.base(w, h, t, ShotDiff.hashes(frame(), w, w, h, t))
        assertNull(ShotDiff.parseBase("x", w, h, t))
        assertNull(ShotDiff.parseBase("$w,$h,$t:@@", w, h, t))
        val short = ShotDiff.base(w, h, t, ShotDiff.hashes(frame(), w, w, h, t).copyOf(11 * 24 - 1))
        assertNull(ShotDiff.parseBase(short, w, h, t))
        assertNull(ShotDiff.parseBase(null, w, h, t))
        assertNull(ShotDiff.parseBase("", w, h, t))
        assertTrue(ShotDiff.parseBase(good, w, h, t) != null)
    }

    @Test fun roundTrip() {
        val hs = ShotDiff.hashes(frame(), w, w, h, t)
        assertArrayEquals(hs, ShotDiff.parseBase(ShotDiff.base(w, h, t, hs), w, h, t))
        assertTrue(ShotDiff.base(w, h, t, hs).startsWith("346,768,32:"))
    }

    @Test fun paddingIgnored() {
        val a = ShotDiff.hashes(frame(rowPix = w), w, w, h, t)
        val b = ShotDiff.hashes(frame(rowPix = 352, pad = 0x7777), 352, w, h, t)
        val c = ShotDiff.hashes(frame(rowPix = 352, pad = 0x1111), 352, w, h, t)
        assertArrayEquals(a, b)
        assertArrayEquals(b, c)
    }

    @Test fun edgeTileRect() {
        assertEquals(listOf(listOf(320, 736, 346, 768)), rects(verdict { paint(it, w, 345, 767) }))
    }

    @Test fun frameMustHaveTheScreensShape() {
        assertTrue(ShotDiff.sameShape(346, 768, 1080, 2400))   // 345.6 rounded
        assertTrue(ShotDiff.sameShape(1080, 2400, 1080, 2400))
        assertTrue(!ShotDiff.sameShape(346, 768, 2400, 1080))  // portrait mirror, landscape screen
        assertTrue(!ShotDiff.sameShape(346, 768, 1080, 1080))
        assertTrue(!ShotDiff.sameShape(0, 768, 1080, 2400))
    }

    @Test fun singlePixelChangeChangesHash() {
        val a = frame()
        val b = frame().also { it[70 * w + 40] = it[70 * w + 40] xor 1 }
        val ha = ShotDiff.hashes(a, w, w, h, t)
        val hb = ShotDiff.hashes(b, w, w, h, t)
        val idx = (70 / t) * ((w + t - 1) / t) + 40 / t
        assertNotEquals(ha[idx], hb[idx])
        assertEquals(ha.size - 1, ha.indices.count { ha[it] == hb[it] })
    }
}
