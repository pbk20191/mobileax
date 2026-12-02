package dev.mobileax.daemon

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class TileDiffTest {
    private val tile = 128

    /** A [w]×[h] frame with [rowPix] pixels per row; every pixel distinct. */
    private fun frame(w: Int, h: Int, rowPix: Int = w) = IntArray(rowPix * h) { it }

    private class Out(n: Int = 64) {
        val idx = IntArray(n)
        val w = IntArray(n)
        val h = IntArray(n)
    }

    private fun run(cur: IntArray, prev: IntArray, rowPix: Int, w: Int, h: Int, all: Boolean = false, out: Out = Out()) =
        TileDiff.changed(cur, prev, rowPix, w, h, tile, all, out.idx, out.w, out.h)

    @Test fun identicalFramesHaveNoChanges() {
        val prev = frame(300, 200)
        assertEquals(0, run(prev.clone(), prev, 300, 300, 200))
    }

    @Test fun allReturnsEveryTileWithSizes() {
        val prev = frame(300, 200)
        val out = Out()
        val n = run(prev.clone(), prev, 300, 300, 200, all = true, out = out)
        assertEquals(6, n)
        assertArrayEquals(intArrayOf(0, 1, 2, 3, 4, 5), out.idx.copyOf(n))
        assertArrayEquals(intArrayOf(128, 128, 44, 128, 128, 44), out.w.copyOf(n))
        assertArrayEquals(intArrayOf(128, 128, 128, 72, 72, 72), out.h.copyOf(n))
    }

    @Test fun detectsLastPixelOfTile() {
        val prev = frame(300, 200)
        val cur = prev.clone().also { it[127 * 300 + 127] = -1 }
        val out = Out()
        assertEquals(1, run(cur, prev, 300, 300, 200, out = out))
        assertEquals(0, out.idx[0])
    }

    @Test fun edgeTilesAreClipped() {
        val prev = frame(300, 200)
        val cur = prev.clone().also { it[199 * 300 + 299] = -1 }
        val out = Out()
        assertEquals(1, run(cur, prev, 300, 300, 200, out = out))
        assertEquals(5, out.idx[0])
        assertEquals(44, out.w[0])
        assertEquals(72, out.h[0])
    }

    @Test fun ignoresPaddingPastWidth() {
        val prev = frame(300, 200, rowPix = 320)
        val padding = prev.clone().also { it[10 * 320 + 310] = -1 }
        assertEquals(0, run(padding, prev, 320, 300, 200))

        val visible = prev.clone().also { it[10 * 320 + 299] = -1 }
        val out = Out()
        assertEquals(1, run(visible, prev, 320, 300, 200, out = out))
        assertEquals(2, out.idx[0])
    }

    @Test fun reportsTilesInRowMajorOrder() {
        val prev = frame(300, 200)
        val cur = prev.clone().also {
            it[150 * 300 + 150] = -1 // tile 4 (row 1, col 1)
            it[10 * 300 + 150] = -1  // tile 1 (row 0, col 1)
        }
        val out = Out()
        val n = run(cur, prev, 300, 300, 200, out = out)
        assertEquals(2, n)
        assertArrayEquals(intArrayOf(1, 4), out.idx.copyOf(n))
    }
}
