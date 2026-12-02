package dev.mobileax.daemon

import java.util.Base64

/**
 * `screenshot_diff`'s pure part: 64-bit hashes of [tile]-px tiles, the
 * `W,H,TILE:BASE64` string the caller hands back as `since=`, and the
 * same / changed regions / full verdict. No Android types, so JVM-tested.
 */
internal object ShotDiff {
    const val DEFAULT_TILE = 32
    private const val MAX_PARTS = 3

    sealed interface Verdict {
        object Full : Verdict
        object Same : Verdict
        /** Frame px `[l, t, r, b)`, clamped to the frame. */
        class Parts(val rects: List<IntArray>) : Verdict
    }

    /** One hash per tile, row-major. [px] rows are [rowPix] wide; only the first [w] pixels of a row count. */
    fun hashes(px: IntArray, rowPix: Int, w: Int, h: Int, tile: Int): LongArray {
        val tx = (w + tile - 1) / tile
        val ty = (h + tile - 1) / tile
        val out = LongArray(tx * ty)
        for (row in 0 until ty) {
            val y0 = row * tile
            val y1 = minOf(h, y0 + tile)
            for (col in 0 until tx) {
                val x0 = col * tile
                val x1 = minOf(w, x0 + tile)
                var hh = -0x340d631b7bdddcdbL // FNV-1a 64 offset basis
                for (y in y0 until y1) {
                    var i = y * rowPix + x0
                    val end = y * rowPix + x1
                    while (i < end) {
                        hh = (hh xor (px[i].toLong() and 0xFFFFFFFFL)) * 0x100000001b3L
                        i++
                    }
                }
                hh = hh xor (hh ushr 33)
                hh *= -0xae502812aa7333L
                hh = hh xor (hh ushr 33)
                out[row * tx + col] = hh
            }
        }
        return out
    }

    /**
     * Whether a [w]×[h] frame shows a [sw]×[sh] screen edge to edge (within 2%,
     * for the scale's rounding). Not so for a mirror made before a rotation,
     * which letterboxes: its frame px don't map to screen px by scaling.
     */
    fun sameShape(w: Int, h: Int, sw: Int, sh: Int): Boolean {
        if (w <= 0 || h <= 0 || sw <= 0 || sh <= 0) return false
        val a = w.toLong() * sh
        val b = h.toLong() * sw
        return kotlin.math.abs(a - b) * 50 <= a
    }

    fun base(w: Int, h: Int, tile: Int, hashes: LongArray): String {
        val b = ByteArray(hashes.size * 8)
        for (i in hashes.indices) {
            val v = hashes[i]
            for (k in 0 until 8) b[i * 8 + k] = (v ushr (56 - 8 * k)).toByte()
        }
        return "$w,$h,$tile:" + Base64.getEncoder().encodeToString(b)
    }

    /** The hashes in [since] when it was made for a [w]×[h] frame in [tile]-px tiles, else null. */
    fun parseBase(since: String?, w: Int, h: Int, tile: Int): LongArray? {
        if (since == null) return null
        val colon = since.indexOf(':')
        if (colon < 0 || since.substring(0, colon) != "$w,$h,$tile") return null
        val b = try {
            Base64.getDecoder().decode(since.substring(colon + 1))
        } catch (_: IllegalArgumentException) {
            return null
        }
        val n = ((w + tile - 1) / tile) * ((h + tile - 1) / tile)
        if (b.size != n * 8) return null
        return LongArray(n) { i ->
            var v = 0L
            for (k in 0 until 8) v = (v shl 8) or (b[i * 8 + k].toLong() and 0xFF)
            v
        }
    }

    fun decide(cur: LongArray, prev: LongArray?, w: Int, h: Int, tile: Int): Verdict {
        if (prev == null || prev.size != cur.size) return Verdict.Full
        val tx = (w + tile - 1) / tile
        val ty = (h + tile - 1) / tile
        val changed = BooleanArray(cur.size) { cur[it] != prev[it] }
        if (changed.none { it }) return Verdict.Same
        // 8-connected components of changed tiles, each as its tile bounding box.
        val seen = BooleanArray(cur.size)
        val stack = IntArray(cur.size)
        val rects = ArrayList<IntArray>()
        var area = 0L
        for (start in changed.indices) {
            if (!changed[start] || seen[start]) continue
            if (rects.size == MAX_PARTS) return Verdict.Full
            var c0 = tx; var r0 = ty; var c1 = -1; var r1 = -1
            var sp = 0
            stack[sp++] = start
            seen[start] = true
            while (sp > 0) {
                val i = stack[--sp]
                val c = i % tx
                val r = i / tx
                c0 = minOf(c0, c); c1 = maxOf(c1, c); r0 = minOf(r0, r); r1 = maxOf(r1, r)
                for (dr in -1..1) for (dc in -1..1) {
                    val nr = r + dr
                    val nc = c + dc
                    if (nr !in 0 until ty || nc !in 0 until tx) continue
                    val j = nr * tx + nc
                    if (changed[j] && !seen[j]) { seen[j] = true; stack[sp++] = j }
                }
            }
            val rect = intArrayOf(c0 * tile, r0 * tile, minOf(w, (c1 + 1) * tile), minOf(h, (r1 + 1) * tile))
            area += (rect[2] - rect[0]).toLong() * (rect[3] - rect[1])
            rects.add(rect)
        }
        if (area * 2 > w.toLong() * h) return Verdict.Full
        return Verdict.Parts(rects)
    }
}
