package dev.mobileax.daemon

import java.nio.IntBuffer

/**
 * The tile stream's memory of what it last sent: that frame's pixels and
 * frameSeq, and which tiles of the next frame differ from it.
 *
 * [diff] the new frame, build and send its packet, then [commit]. A frame
 * that was never committed (its packet failed) is not the baseline, so the
 * next diff is still against what the viewer actually has.
 */
internal class TileFrames(private val tile: Int) {
    private var w = -1
    private var h = -1
    private var stride = -1
    private var rows = -1

    /** The frame being diffed and the last frame sent, each stride×rows pixels. */
    private var cur = IntArray(0)
    private var prev = IntArray(0)
    private var curBuf: IntBuffer = IntBuffer.wrap(cur)
    private var prevBuf: IntBuffer = IntBuffer.wrap(prev)

    /** frameSeq of the last frame sent; -1 before the first. */
    private var lastSeq = -1L
    private var pendingSeq = -1L

    var totalTiles = 0
        private set

    /** The last [diff] covered every tile: first frame, new size, or asked to. */
    var forced = false
        private set

    var changedIdx = IntArray(0)
        private set
    var changedW = IntArray(0)
        private set
    var changedH = IntArray(0)
        private set

    /** What the two pixel copies hold. */
    val bufferBytes: Long get() = 2L * stride * rows * 4

    /**
     * Changed tiles of frame [seq] — a [w]×[h] picture in a bitmap of [stride]×[rows]
     * pixels, which [copy] writes in full into the buffer it is handed — or
     * [SAME_FRAME] when [seq] is the frame last committed and nothing forces a resend.
     * A new size, or [force], reports every tile.
     */
    fun diff(seq: Long, w: Int, h: Int, stride: Int, rows: Int, force: Boolean, copy: (IntBuffer) -> Unit): Int {
        forced = resize(w, h, stride, rows) || force
        if (!forced && seq == lastSeq) return SAME_FRAME
        curBuf.clear()
        copy(curBuf)
        pendingSeq = seq
        return TileDiff.changed(cur, prev, stride, w, h, tile, forced, changedIdx, changedW, changedH)
    }

    /** The frame of the last [diff] reached the viewer: it is the new baseline. */
    fun commit() {
        val a = prev; prev = cur; cur = a
        val b = prevBuf; prevBuf = curBuf; curBuf = b
        lastSeq = pendingSeq
    }

    /** Sizes everything for a new frame geometry; true when it changed. */
    private fun resize(w: Int, h: Int, stride: Int, rows: Int): Boolean {
        if (w == this.w && h == this.h && stride == this.stride && rows == this.rows) return false
        this.w = w
        this.h = h
        this.stride = stride
        this.rows = rows
        totalTiles = ((w + tile - 1) / tile) * ((h + tile - 1) / tile)
        changedIdx = IntArray(totalTiles)
        changedW = IntArray(totalTiles)
        changedH = IntArray(totalTiles)
        cur = IntArray(stride * rows)
        prev = IntArray(stride * rows)
        curBuf = IntBuffer.wrap(cur)
        prevBuf = IntBuffer.wrap(prev)
        lastSeq = -1
        return true
    }

    companion object {
        /** [diff]: the frame was already sent. */
        const val SAME_FRAME = -1
    }
}
