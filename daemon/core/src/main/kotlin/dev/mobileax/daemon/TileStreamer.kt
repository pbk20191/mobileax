package dev.mobileax.daemon

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.IntBuffer

/**
 * Tile-based JPEG-diff streamer.
 * 
 * Wire packet (length-prefixed in the existing TCP framing):
 * u8 type
 * 0x00 (DELTA)    : u16 num_tiles, repeated: (u16 idx, u16 w, u16 h, u32 jlen, bytes)
 * 0x01 (KEYFRAME) : u32 jlen, bytes  (full-frame JPEG)
 * 
 * Picks keyframe when ≥ 50% of tiles changed in one frame, otherwise emits
 * a delta containing only the changed tiles. Idle keep-alive (every
 * [.IDLE_INTERVAL_MS]) sends a 3-byte empty delta so the viewer
 * can detect disconnects without burning bandwidth on a static screen.
 *
 * A frame the mirror hasn't replaced since the last packet ([Screenshot.Mirror.frameSeq])
 * is not read at all. A new one is copied out once and compared with the
 * last frame sent, tile by tile ([TileDiff]).
 */
internal class TileStreamer(private val mirror: Screenshot.Mirror, quality: Int, tileEdge: Int) {
    private val quality: Int = if (quality in 1..100) quality else 80
    private val tileEdge: Int = if (tileEdge > 0) tileEdge else DEFAULT_TILE

    // Per-stream state, lazily sized in initIfNeeded().
    private var srcW = -1
    private var srcH = -1
    private var rowPix = -1
    private var bufRows = -1
    private var tilesX = 0
    private var tilesY = 0
    private var totalTiles = 0
    /** The frame's pixels (row stride [rowPix]) and the last frame sent. */
    private var cur = IntArray(0)
    private var prev = IntArray(0)
    /** frameSeq of the last frame sent; -1 before the first. */
    private var lastSeq = -1L
    private lateinit var changedIdx: IntArray
    private lateinit var changedW: IntArray
    private lateinit var changedH: IntArray

    private val packetBuf = ByteArrayOutputStream(64 * 1024)
    private val jpegScratch = ByteArrayOutputStream(32 * 1024)

    /** Next wire packet. `forceKeyframe` for the first one. */
    suspend fun nextPacket(forceKeyframe: Boolean): ByteArray =
        mirror.withFrame { bmp, _ -> buildPacket(bmp, forceKeyframe) }

    /** Runs while the mirror's frame is held, so `bmp` can't be swapped mid-read. */
    private fun buildPacket(bmp: Bitmap?, forceKeyframe: Boolean): ByteArray {
        if (bmp == null) {
            // No frame yet — send an empty delta so the viewer at least sees
            // liveness.
            return EMPTY_DELTA
        }
        val dispW = mirror.outW
        val dispH = mirror.outH
        val seq = mirror.frameSeq
        // A new size (rotation, a recreated mirror) can't be diffed against the old frame.
        val force = initIfNeeded(dispW, dispH, bmp.width, bmp.height) || forceKeyframe
        if (!force && seq == lastSeq) return EMPTY_DELTA

        bmp.copyPixelsToBuffer(IntBuffer.wrap(cur))
        val changed = TileDiff.changed(cur, prev, rowPix, dispW, dispH, tileEdge, force, changedIdx, changedW, changedH)

        val keyframe = force || (changed * 2 >= totalTiles)
        packetBuf.reset()
        val dos = DataOutputStream(packetBuf)
        try {
            if (keyframe) {
                writeKeyframe(dos, bmp, dispW, dispH)
            } else {
                writeDelta(dos, bmp, changed)
            }
        } catch (_: IOException) {
            // Buffer writes don't really throw IOException, but the contract
            // forces us to handle it.
            return EMPTY_DELTA
        }
        val t = prev
        prev = cur
        cur = t
        lastSeq = seq
        return packetBuf.toByteArray()
    }

    @Throws(IOException::class)
    private fun writeKeyframe(dos: DataOutputStream, bmp: Bitmap, dispW: Int, dispH: Int) {
        dos.writeByte(TYPE_KEYFRAME.toInt())
        jpegScratch.reset()
        val toEncode: Bitmap?
        var recycle = false
        if (bmp.getWidth() == dispW) {
            toEncode = bmp
        } else {
            // Cached has row-stride padding past the logical display width;
            // crop to the visible area before encoding.
            toEncode = Bitmap.createBitmap(bmp, 0, 0, dispW, dispH)
            recycle = true
        }
        toEncode.compress(Bitmap.CompressFormat.JPEG, quality, jpegScratch)
        if (recycle) toEncode.recycle()
        val jpeg = jpegScratch.toByteArray()
        dos.writeInt(jpeg.size)
        dos.write(jpeg)
    }

    @Throws(IOException::class)
    private fun writeDelta(dos: DataOutputStream, bmp: Bitmap, changed: Int) {
        dos.writeByte(TYPE_DELTA.toInt())
        dos.writeShort(changed)
        for (i in 0..<changed) {
            val idx = changedIdx[i]
            val tw = changedW[i]
            val th = changedH[i]
            val tx = (idx % tilesX) * tileEdge
            val ty = (idx / tilesX) * tileEdge
            val tileBmp = Bitmap.createBitmap(bmp, tx, ty, tw, th)
            jpegScratch.reset()
            tileBmp.compress(Bitmap.CompressFormat.JPEG, quality, jpegScratch)
            tileBmp.recycle()
            val jbytes = jpegScratch.toByteArray()
            dos.writeShort(idx)
            dos.writeShort(tw)
            dos.writeShort(th)
            dos.writeInt(jbytes.size)
            dos.write(jbytes)
        }
    }

    /**
     * Sizes the per-stream state for a [w]×[h] frame held in a [stride]×[rows]
     * bitmap (copyPixelsToBuffer copies all of it); true when it changed.
     */
    private fun initIfNeeded(w: Int, h: Int, stride: Int, rows: Int): Boolean {
        if (w == srcW && h == srcH && stride == rowPix && rows == bufRows) return false
        srcW = w
        srcH = h
        rowPix = stride
        bufRows = rows
        tilesX = (w + tileEdge - 1) / tileEdge
        tilesY = (h + tileEdge - 1) / tileEdge
        totalTiles = tilesX * tilesY
        changedIdx = IntArray(totalTiles)
        changedW = IntArray(totalTiles)
        changedH = IntArray(totalTiles)
        cur = IntArray(stride * rows)
        prev = IntArray(stride * rows)
        Logx.i("tilejpeg: stream ${w}x$h tile=$tileEdge ($tilesX x $tilesY = $totalTiles tiles), q=$quality")
        return true
    }

    companion object {
        const val IDLE_INTERVAL_MS: Long = 500L
        private const val DEFAULT_TILE = 128
        private const val TYPE_DELTA: Byte = 0
        private const val TYPE_KEYFRAME: Byte = 1

        /** Pre-built 3-byte empty-delta packet (type=0, num_tiles=0).  */
        private val EMPTY_DELTA = byteArrayOf(TYPE_DELTA, 0, 0)
    }
}
