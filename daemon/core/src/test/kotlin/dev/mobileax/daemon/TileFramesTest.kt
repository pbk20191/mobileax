package dev.mobileax.daemon

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.IntBuffer

class TileFramesTest {
    /** 300×200 frames, 128px tiles: 3×2 = 6 tiles. */
    private val w = 300
    private val h = 200

    private fun pixels(stride: Int = w, rows: Int = h, change: Int = -1) =
        IntArray(stride * rows) { it }.also { if (change >= 0) it[change] = -1 }

    private var copies = 0

    /** A copy callback that writes [px] into the buffer it is handed. */
    private fun from(px: IntArray): (IntBuffer) -> Unit = { b -> copies++; b.put(px) }

    private fun TileFrames.next(seq: Long, px: IntArray, force: Boolean = false, stride: Int = w, rows: Int = h) =
        diff(seq, w, h, stride, rows, force, from(px))

    @Test fun firstFrameIsForcedAndHasEveryTile() {
        val f = TileFrames(128)
        assertEquals(6, f.next(1, pixels()))
        assertTrue(f.forced)
        assertEquals(6, f.totalTiles)
    }

    @Test fun sameSeqAfterCommitSkipsWithoutCopying() {
        val f = TileFrames(128)
        f.next(1, pixels()); f.commit()
        copies = 0
        assertEquals(TileFrames.SAME_FRAME, f.next(1, pixels()))
        assertEquals(0, copies)
    }

    @Test fun newSeqDiffsAgainstTheCommittedFrame() {
        val f = TileFrames(128)
        f.next(1, pixels()); f.commit()
        assertEquals(1, f.next(2, pixels(change = 150 * w + 150)))
        assertFalse(f.forced)
        assertArrayEquals(intArrayOf(4), f.changedIdx.copyOf(1))
        assertEquals(128, f.changedW[0])
        assertEquals(72, f.changedH[0])
    }

    @Test fun newSeqWithIdenticalPixelsHasNoChanges() {
        val f = TileFrames(128)
        f.next(1, pixels()); f.commit()
        assertEquals(0, f.next(2, pixels()))
    }

    @Test fun anUncommittedFrameIsNotTheBaseline() {
        // The packet for seq 2 failed to encode: the viewer never got it.
        val f = TileFrames(128)
        f.next(1, pixels()); f.commit()
        val changed = pixels(change = 10 * w + 10)
        assertEquals(1, f.next(2, changed))
        assertEquals(1, f.next(2, changed))
    }

    @Test fun forceBypassesTheSameFrameSkip() {
        val f = TileFrames(128)
        f.next(1, pixels()); f.commit()
        assertEquals(6, f.next(1, pixels(), force = true))
        assertTrue(f.forced)
    }

    @Test fun aNewStrideOrRowCountForcesEveryTile() {
        val f = TileFrames(128)
        f.next(1, pixels()); f.commit()
        assertEquals(6, f.next(2, pixels(stride = 320), stride = 320))
        assertTrue(f.forced)
        f.commit()
        assertEquals(6, f.next(3, pixels(stride = 320, rows = 210), stride = 320, rows = 210))
        assertTrue(f.forced)
    }

    @Test fun paddingPastTheWidthIsIgnored() {
        val f = TileFrames(128)
        f.next(1, pixels(stride = 320), stride = 320); f.commit()
        assertEquals(0, f.next(2, pixels(stride = 320, change = 10 * 320 + 310), stride = 320))
    }

    @Test fun bufferBytesCoverBothFrames() {
        val f = TileFrames(128)
        f.next(1, pixels(stride = 320, rows = 210), stride = 320, rows = 210)
        assertEquals(2L * 320 * 210 * 4, f.bufferBytes)
    }
}
