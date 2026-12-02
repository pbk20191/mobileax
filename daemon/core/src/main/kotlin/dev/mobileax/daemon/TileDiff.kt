package dev.mobileax.daemon

import kotlin.math.min

/**
 * Which tiles of a frame changed, by comparing pixels directly.
 *
 * A plain int loop: ART doesn't vectorize Arrays.mismatch or
 * ByteBuffer.mismatch (they measured slower than this on an arm64
 * emulator), and a hash per tile can collide and drop a changed tile.
 * Each tile stops at its first differing pixel.
 */
internal object TileDiff {
    /**
     * Tiles of a [w]×[h] frame (row stride [rowPix] pixels) where [cur] and [prev] differ,
     * or every tile when [all]. Writes tile index, width and height into [outIdx]/[outW]/[outH]
     * in row-major order; returns how many.
     */
    fun changed(
        cur: IntArray, prev: IntArray, rowPix: Int, w: Int, h: Int, tile: Int, all: Boolean,
        outIdx: IntArray, outW: IntArray, outH: IntArray,
    ): Int {
        val tilesX = (w + tile - 1) / tile
        val tilesY = (h + tile - 1) / tile
        var n = 0
        for (row in 0..<tilesY) {
            val ty = row * tile
            val th = min(tile, h - ty)
            for (col in 0..<tilesX) {
                val tx = col * tile
                val tw = min(tile, w - tx)
                if (all || differs(cur, prev, rowPix, tx, ty, tw, th)) {
                    outIdx[n] = row * tilesX + col
                    outW[n] = tw
                    outH[n] = th
                    n++
                }
            }
        }
        return n
    }

    private fun differs(cur: IntArray, prev: IntArray, rowPix: Int, tx: Int, ty: Int, tw: Int, th: Int): Boolean {
        for (y in ty..<ty + th) {
            val off = y * rowPix + tx
            for (i in off..<off + tw) if (cur[i] != prev[i]) return true
        }
        return false
    }
}
