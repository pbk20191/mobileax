package dev.mobileax.daemon

import android.annotation.TargetApi
import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.Bitmap.CompressFormat
import android.graphics.ColorSpace
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.SystemClock
import android.view.Display
import dev.mobileax.daemon.Loop.mainHandler
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.nio.IntBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.Volatile
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

/**
 * Fast screenshot via a VirtualDisplay that mirrors the default display into
 * an ImageReader at the output resolution. Caller-controlled args:
 * size    — long-edge in pixels (default 768)
 * quality — JPEG quality 1..100 (default 80, ignored for PNG)
 * format  — "jpeg" (default), "webp", or "png"
 * max=1   — shortcut for native resolution
 * 
 * Mirror is recreated on size change (~50 ms one-time cost). Encode-only
 * changes (quality, format) are free.
 */
internal class Screenshot(private val ua: UiAutomation) {
    private val sourceSize: Point = lookupSourceSize() // (0,0) if lookup failed
    private val displayManager: DisplayManager? // null if framework init failed
    private var mirrorAvailable = false
    private val mirrorsMutex = Mutex()

    /*
     * Mirrors are made on demand and dropped when idle. A mirror recomposites
     * every frame the screen changes (measured on SDK 36 while scrolling:
     * surfaceflinger ~2x, the emulator ~15% more CPU), and an agent takes a
     * screenshot every few seconds at most, which DisplayCapture serves in
     * ~20-40 ms more. So: streams make one; screenshots use one that is
     * already up, or make one when they come in a burst; one unused for
     * IDLE_MS (and not held by a stream) is closed. Guarded by mirrorsMutex.
     */
    private val lastUse = HashMap<Int, Long>()
    /** Streams on each mirror. A held mirror replaced (rotation, the cache
     *  full) is [retired]: closed when its last stream lets go, not before. */
    private val held = java.util.IdentityHashMap<Mirror, Int>()
    private val retired = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Mirror, Boolean>())

    /** Closes [m] now, or when its streams end. Under mirrorsMutex. */
    private fun dispose(m: Mirror) {
        if ((held[m] ?: 0) > 0) retired.add(m) else Loop.scope.launch { m.close() }
    }
    private val recentShots = ArrayDeque<Long>()

    // Insertion-ordered cache keyed by long-edge resolution.
    // First call for a size pays ~50 ms; subsequent calls are warm.
    private val mirrors: LinkedHashMap<Int?, Mirror?> =
        object : LinkedHashMap<Int?, Mirror?>(8, 0.75f, true) {
            override fun removeEldestEntry(e: MutableMap.MutableEntry<Int?, Mirror?>): Boolean {
                if (size > MAX_CACHED_MIRRORS) {
                    e.value?.let { dispose(it) }
                    return true
                }
                return false
            }
        }

    /** Package-private: H264Streamer reuses these to build its own
     * MediaCodec-backed VirtualDisplay without re-running framework init.  */
    fun displayManager(): DisplayManager = displayManager!!

    fun sourceSize(): Point {
        return sourceSize
    }

    init {
        var dm: DisplayManager? = null
        try {
            dm = initDisplayManager()
        } catch (t: Throwable) {
            Logx.bootWarn("screenshot: DisplayManager init failed", t)
        }
        this.displayManager = dm
    }

    /** Creates the default 768 px mirror; call once after construction.
     *  `setprop debug.mobax.mirror 0` before the daemon starts skips it, to
     *  exercise the no-mirror path on a device that has one. */
    suspend fun probeMirror() {
        val dm = displayManager
        var ok = false
        val off = try {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
                .invoke(null, "debug.mobax.mirror") == "0"
        } catch (_: Throwable) { false }
        if (off) Logx.boot("screenshot: mirror off (debug.mobax.mirror=0)")
        if (dm != null && !off) {
            try {
                // Only whether one can be made: it is made again when wanted.
                val m: Mirror = Mirror.create(dm, sourceSize, 768)
                ok = true
                Logx.i("screenshot: mirror ${m.outW}x${m.outH} of display ${sourceSize.x}x${sourceSize.y} works; made on demand")
                m.close()
            } catch (t: Throwable) {
                Logx.bootWarn("screenshot: mirror probe failed", t)
            }
        }
        this.mirrorAvailable = ok
        // The first DisplayCapture call pays for reflection and the binder (~100-500 ms).
        withContext(Loop.Work) {
            val s = currentScreen()
            DisplayCapture.capture(0.05f, null, s.x, s.y, currentRotation())?.recycle()
        }
        Loop.scope.launch { closeIdleMirrors() }
    }

    /** Closes mirrors no stream holds and no screenshot used for IDLE_MS. */
    private suspend fun closeIdleMirrors() {
        while (true) {
            delay(IDLE_MS / 3)
            val now = SystemClock.uptimeMillis()
            val idle = mirrorsMutex.withLock {
                mirrors.keys.filterNotNull()
                    .filter { k -> (mirrors[k]?.let { held[it] } ?: 0) == 0 && now - (lastUse[k] ?: 0) >= IDLE_MS }
                    .mapNotNull { k -> lastUse.remove(k); mirrors.remove(k) }
            }
            for (m in idle) {
                Logx.i("screenshot: closing idle mirror ${m.outW}x${m.outH}")
                m.close()
            }
        }
    }

    /** A screenshot now: true when it is one of a burst (BURST within BURST_MS), worth a mirror. */
    private fun burst(): Boolean {
        val now = SystemClock.uptimeMillis()
        synchronized(recentShots) {
            recentShots.addLast(now)
            while (recentShots.isNotEmpty() && now - recentShots.first() > BURST_MS) recentShots.removeFirst()
            return recentShots.size >= BURST
        }
    }

    /** The mirror at [longEdge] if one is up, else (in a burst) a new one, else null. */
    private suspend fun mirrorIfWorth(longEdge: Int): Mirror? {
        val inBurst = burst()
        if (!mirrorAvailable) return null
        val up = mirrorsMutex.withLock { mirrors.containsKey(longEdge) }
        return if (up || inBurst) mirrorAt(longEdge) else null
    }

    /** Runs [block] (a stream) on the mirror for [args], which stays up meanwhile. */
    suspend fun <T> withMirror(args: CaptureArgs, block: suspend (Mirror) -> T): T {
        check(mirrorAvailable) { "mirror unavailable" }
        val edge = resolveLongEdge(args)
        val m = mirrorAt(edge, hold = true)
        try {
            return block(m)
        } finally {
            withContext(NonCancellable) {
                mirrorsMutex.withLock {
                    val left = (held[m] ?: 1) - 1
                    if (left > 0) held[m] = left else held.remove(m)
                    lastUse[edge] = SystemClock.uptimeMillis()
                    if (left <= 0 && retired.remove(m)) Loop.scope.launch { m.close() }
                }
            }
        }
    }

    suspend fun capture(args: CaptureArgs): ByteArray {
        args.rect?.let { return captureRegion(it, args) }
        val longEdge = resolveLongEdge(args)
        val quality: Int = clampQuality(args.quality)
        val png: Boolean = isPng(args.format)

        var result: ByteArray
        val mirror = try { mirrorIfWorth(longEdge) } catch (t: Throwable) {
            Logx.w("screenshot: mirror failed, falling back", t); null
        }
        if (mirror != null) {
            try {
                result = mirror.encodeLatest(args.format, quality)
            } catch (t: Throwable) {
                Logx.w("screenshot: mirror capture failed, falling back", t)
                result = withContext(Loop.Work) { fallbackCapture(longEdge, quality, args.format) }
            }
        } else {
            result = withContext(Loop.Work) { fallbackCapture(longEdge, quality, args.format) }
        }

        // Optional FLAG_SECURE detection. It shells out to dumpsys, so keep
        // the hot screenshot path pure unless the caller explicitly asks.
        val threshold = if (png) 32 * 1024 else 12 * 1024
        if (args.secureCheck && result.size < threshold) {
            val secureWin: String? = withContext(Loop.Work) { findSecureWindow() }
            if (secureWin != null) {
                return ("ERR:secure-window:$secureWin")
                    .toByteArray(StandardCharsets.UTF_8)
            }
        }
        return result
    }

    /**
     * One element: cut from a native-size frame so a small element keeps its
     * pixels, then scaled to fit [CaptureArgs.longEdge].
     */
    private suspend fun captureRegion(rect: android.graphics.Rect, args: CaptureArgs): ByteArray {
        val fit = if (args.longEdge > 0) args.longEdge else 768
        val quality = clampQuality(args.quality)
        val screen = currentScreen()
        // A mirror just made may have no frame yet: then as without one.
        try {
            mirrorIfWorth(max(sourceSize.x, sourceSize.y))?.let {
                return it.encodeRegion(rect, screen.x, screen.y, fit, args.format, quality)
            }
        } catch (t: Throwable) {
            Logx.w("screenshot: mirror region failed, falling back", t)
        }
        return try {
            withContext(Loop.Work) {
                // Only the element, composited at the size it is sent at.
                val r = android.graphics.Rect(rect)
                if (r.intersect(0, 0, screen.x, screen.y)) {
                    val s = min(1f, fit.toFloat() / max(r.width(), r.height()))
                    DisplayCapture.capture(s, r, screen.x, screen.y, currentRotation())?.let { b ->
                        try { return@withContext encode(b, args.format, quality) } finally { b.recycle() }
                    }
                }
                val full = ua.takeScreenshot() ?: return@withContext "ERR:screenshot-null".toByteArray()
                try { encodeRegion(full, full.width, full.height, rect, full.width, full.height, fit, args.format, quality) }
                finally { full.recycle() }
            }
        } catch (t: Throwable) {
            ("ERR:screenshot-failed:" + t.javaClass.simpleName + ":" + t.message).toByteArray()
        }
    }

    /**
     * `screenshot_diff`: this frame's tile hashes against [CaptureArgs.since],
     * and only the changed regions (or nothing, or the whole frame). Any
     * capture path works: a path change only makes the tiles differ.
     */
    suspend fun captureDiff(args: CaptureArgs): ByteArray {
        val longEdge = resolveLongEdge(args)
        val quality = clampQuality(args.quality)
        val tile = if (args.tile > 0) args.tile else ShotDiff.DEFAULT_TILE
        val screen = currentScreen()
        val mirror = try { mirrorIfWorth(longEdge) } catch (t: Throwable) {
            Logx.w("screenshot_diff: mirror failed, falling back", t); null
        }
        if (mirror != null) {
            try {
                withContext(Loop.Work) {
                    mirror.withFrame { bmp, _ ->
                        bmp?.let { diffReply(it, mirror.outW, mirror.outH, screen, tile, args, quality) }
                    }
                }?.let { return it }
            } catch (t: Throwable) {
                Logx.w("screenshot_diff: mirror capture failed, falling back", t)
            }
        }
        return withContext(Loop.Work) {
            try {
                val bmp = fallbackBitmap(longEdge) ?: return@withContext "ERR:screenshot-null".toByteArray()
                try { diffReply(bmp, bmp.width, bmp.height, screen, tile, args, quality) } finally { bmp.recycle() }
            } catch (t: Throwable) {
                ("ERR:screenshot-failed:" + t.javaClass.simpleName + ":" + t.message).toByteArray()
            }
        }
    }

    /** The reply for the first [w]×[h] pixels of [bmp], which show a [screen]-sized screen. */
    private fun diffReply(bmp: Bitmap, w: Int, h: Int, screen: Point, tile: Int, args: CaptureArgs, quality: Int): ByteArray {
        val rowPix = bmp.rowBytes / 4
        val px = IntArray(rowPix * bmp.height)
        bmp.copyPixelsToBuffer(IntBuffer.wrap(px))
        // A letterboxed frame (a mirror from before a rotation): send it whole and
        // keep no baseline, since its rects wouldn't be screen coordinates.
        val mapped = ShotDiff.sameShape(w, h, screen.x, screen.y)
        val hashes = ShotDiff.hashes(px, rowPix, w, h, tile)
        val verdict = if (!mapped) ShotDiff.Verdict.Full
            else ShotDiff.decide(hashes, ShotDiff.parseBase(args.since, w, h, tile), w, h, tile)
        val (kind, rects) = when (verdict) {
            ShotDiff.Verdict.Same -> "same" to emptyList()
            ShotDiff.Verdict.Full -> "full" to listOf(intArrayOf(0, 0, w, h))
            is ShotDiff.Verdict.Parts -> "parts" to verdict.rects
        }
        val images = rects.map { r ->
            val whole = r[0] == 0 && r[1] == 0 && r[2] == bmp.width && r[3] == bmp.height
            val part = if (whole) bmp else Bitmap.createBitmap(bmp, r[0], r[1], r[2] - r[0], r[3] - r[1])
            try { encode(part, args.format, quality) } finally { if (!whole) part.recycle() }
        }
        val sw = screen.x.toLong()
        val sh = screen.y.toLong()
        val head = StringBuilder(256)
            .append("{\"kind\":\"").append(kind).append("\",\"w\":").append(w).append(",\"h\":").append(h)
            .append(",\"screen\":[").append(sw).append(',').append(sh).append("],\"tile\":").append(tile)
            .append(",\"hashes\":\"").append(if (mapped) ShotDiff.base(w, h, tile, hashes) else "").append("\",\"parts\":[")
        rects.forEachIndexed { i, r ->
            if (i > 0) head.append(',')
            // Frame px to screen px: left/top down, right/bottom up, so the rect covers the region.
            val l = r[0] * sw / w
            val t = r[1] * sh / h
            val rr = minOf(sw, (r[2] * sw + w - 1) / w)
            val b = minOf(sh, (r[3] * sh + h - 1) / h)
            head.append("{\"rect\":[").append(l).append(',').append(t).append(',').append(rr).append(',').append(b)
                .append("],\"len\":").append(images[i].size).append('}')
        }
        head.append("]}")
        val hb = head.toString().toByteArray(StandardCharsets.UTF_8)
        val out = ByteArrayOutputStream(4 + hb.size + images.sumOf { it.size })
        out.write(hb.size ushr 24); out.write(hb.size ushr 16); out.write(hb.size ushr 8); out.write(hb.size)
        out.write(hb)
        images.forEach { out.write(it) }
        return out.toByteArray()
    }

    /** The mirror for [longEdge], made if need be; [hold]: a stream's, counted in the same step. */
    private suspend fun mirrorAt(longEdge: Int, hold: Boolean = false): Mirror = mirrorsMutex.withLock {
        lastUse[longEdge] = SystemClock.uptimeMillis()
        val dm = displayManager!!
        val have = mirrors[longEdge]
        // A SurfaceControl mirror is fixed to the orientation it was made in.
        if (have != null && have.display.viaSurfaceControl && have.display.rotation != MirrorDisplay.currentRotation(dm)) {
            mirrors.remove(longEdge)
            dispose(have)
        }
        val m = mirrors[longEdge] ?: Mirror.create(dm, sourceSize, longEdge).also { mirrors[longEdge] = it }
        if (hold) held[m] = (held[m] ?: 0) + 1
        m
    }

    private fun currentRotation(): Int = displayManager?.let { MirrorDisplay.currentRotation(it) } ?: 0

    /** The screen's current size (it follows rotation; [sourceSize] doesn't). */
    private fun currentScreen(): Point =
        displayManager?.let { MirrorDisplay.currentSize(it) }?.takeIf { it.x > 0 } ?: sourceSize

    /** No mirror: a frame composited at [longEdge] ([DisplayCapture]), else UiAutomation's full screen scaled down. */
    private fun fallbackCapture(longEdge: Int, quality: Int, format: String?): ByteArray {
        try {
            val b = fallbackBitmap(longEdge) ?: return "ERR:screenshot-null".toByteArray()
            try { return encode(b, format, quality) } finally { b.recycle() }
        } catch (t: Throwable) {
            return ("ERR:screenshot-failed:" + t.javaClass.simpleName + ":" + t.message).toByteArray()
        }
    }

    /** No mirror: a software frame at most [longEdge] long, the caller's to recycle; null if none. */
    private fun fallbackBitmap(longEdge: Int): Bitmap? {
        val screen = currentScreen()
        val s = min(1f, longEdge.toFloat() / max(screen.x, screen.y))
        DisplayCapture.capture(s, null, screen.x, screen.y, currentRotation())?.let { return it }
        var full: Bitmap = ua.takeScreenshot() ?: return null
        try {
            if (full.config == Bitmap.Config.HARDWARE) {
                full = full.copy(Bitmap.Config.ARGB_8888, false).also { full.recycle() } ?: return null
            }
            val ls = longEdge.toFloat() / max(full.width, full.height)
            if (ls >= 1f) return full
            val tw = max(1, (full.width * ls).roundToInt())
            val th = max(1, (full.height * ls).roundToInt())
            return Bitmap.createScaledBitmap(full, tw, th, true).also { if (it !== full) full.recycle() }
        } catch (t: Throwable) {
            full.recycle()
            throw t
        }
    }

    private fun resolveLongEdge(args: CaptureArgs): Int {
        if (args.max) return max(sourceSize.x, sourceSize.y)
        var v = if (args.longEdge > 0) args.longEdge else 768
        if (sourceSize.x > 0) {
            val srcLong = max(sourceSize.x, sourceSize.y)
            if (v > srcLong) v = srcLong
        }
        return v
    }

    // ---- value object ----
    class CaptureArgs {
        var longEdge: Int = 0 // 0 means "default" (768)
        var quality: Int = JPEG_DEFAULT_Q
        var format: String = "jpeg"
        var max: Boolean = false
        var fps: Int = 0 // 0 = uncapped (stream command only)
        var bitrateKbps: Int = 0 // 0 = default (6000 for stream_h264)
        var tile: Int = 0 // 0 = default (128 for stream_tilejpeg)
        var gopSec: Int = 0 // 0 = default (1 for stream_h264)
        var secureCheck: Boolean = false
        /** Only this screen rectangle (an element), at most [longEdge] (default 768) on its long side. */
        var rect: android.graphics.Rect? = null
        /** screenshot_diff: the previous reply's `hashes` (`W,H,TILE:BASE64`). */
        var since: String? = null
    }

    // ---- streaming hook ----
    /** Notified on the mirror's listener thread whenever a fresh frame has
     * landed in `cached`. Implementations MUST be non-blocking.  */
    fun interface FrameListener {
        fun onFrame()
    }

    // ---- mirror pipeline ----
    internal class Mirror private constructor(
        val reader: ImageReader,
        val display: MirrorDisplay,
        @JvmField val outW: Int,
        @JvmField val outH: Int
    ) {
        /** Guards `cached` (and its stride) for readers and the frame swap. */
        private val frameMutex = Mutex()

        /** Serializes pixel copies into `scratch` against each other and close(). */
        private val absorbMutex = Mutex()

        // COW so fanout doesn't need the lock and listeners can come and go safely.
        private val subscribers = CopyOnWriteArrayList<FrameListener>()

        fun subscribe(l: FrameListener?) {
            subscribers.add(l)
        }

        fun unsubscribe(l: FrameListener?) {
            subscribers.remove(l)
        }

        fun hasSubscribers(): Boolean {
            return !subscribers.isEmpty()
        }

        /** Runs [block] with the latest frame (null before the first) and its stride width in pixels. */
        suspend fun <T> withFrame(block: (Bitmap?, Int) -> T): T {
            refresh()
            return frameMutex.withLock { block(cached, cachedRowPix) }
        }

        // The listener thread does the expensive GPU-fence-blocking
        // copyPixelsFromBuffer into `scratch` *without* holding the lock, then
        // briefly takes the lock just to swap scratch <-> cached. Capture
        // threads only ever read `cached` under the lock and never wait on
        // GPU work.
        /** Bumped each time `cached` is replaced; lets streams share one encode per frame.  */
        @Volatile
        var frameSeq: Long = 0
        private var cached: Bitmap? = null // most recent stable frame at stride width
        private var cachedRowPix = 0
        private var scratch: Bitmap? = null // owned by listener thread; swapped in & out
        private var scratchRowPix = 0

        suspend fun encodeLatest(format: String?, quality: Int): ByteArray {
            refresh()
            return frameMutex.withLock { encodeCached(format, quality) }
        }

        /** The latest frame's part under screen rectangle [rect] of a [screenW]×[screenH] screen. */
        suspend fun encodeRegion(rect: android.graphics.Rect, screenW: Int, screenH: Int, fit: Int, format: String?, quality: Int): ByteArray {
            refresh()
            return frameMutex.withLock {
                withContext(Loop.Work) {
                    val c = checkNotNull(cached) { "no frame yet" }
                    encodeRegion(c, outW, outH, rect, screenW, screenH, fit, format, quality)
                }
            }
        }

        private suspend fun encodeCached(format: String?, quality: Int): ByteArray =
            withContext(Loop.Work) {
                val c = checkNotNull(cached) { "no frame yet" }
                val crop = cachedRowPix != outW
                val toEncode = if (crop) Bitmap.createBitmap(c, 0, 0, outW, outH) else c
                try {
                    val baos = ByteArrayOutputStream(64 * 1024)
                    val cf: CompressFormat = compressFormat(format)
                    toEncode.compress(cf, if (cf == CompressFormat.PNG) 100 else quality, baos)
                    baos.toByteArray()
                } finally {
                    if (crop) toEncode.recycle()
                }
            }

        /** ImageReader callbacks; conflated, so frames that land during a copy collapse into one. */
        private val frameSignals = Channel<Unit>(Channel.CONFLATED)

        /**
         * The newest image of a mirror nobody streams from, kept uncopied
         * until a read needs it: an idle cached mirror (a native-size one
         * copies ~24 ms per frame) must not burn CPU and GPU on every frame.
         * Guarded by absorbMutex.
         */
        private var pending: Image? = null

        /**
         * Copies the latest image after each signal, one at a time per
         * mirror: the GPU-fence copy (~8–24 ms per frame) must not queue
         * ahead of taps and dumps on the Work pool, nor behind another
         * mirror's copies.
         */
        private val copier = Loop.scope.launch(Loop.Blocking.limitedParallelism(1)) {
            while (frameSignals.receiveCatching().isSuccess) {
                val img = try {
                    reader.acquireLatestImage()
                } catch (_: Throwable) {
                    null
                } ?: continue
                if (subscribers.isEmpty()) {
                    absorbMutex.withLock {
                        pending?.close()
                        pending = img
                    }
                    continue
                }
                try {
                    absorb(img)
                } catch (_: Throwable) {
                } finally {
                    img.close()
                }
            }
        }

        /** Copies in the frame an idle mirror is holding, if any. */
        private suspend fun refresh() = absorbMutex.withLock {
            val img = pending ?: return@withLock
            pending = null
            try {
                absorbHeld(img)
            } catch (_: Throwable) {
            } finally {
                img.close()
            }
        }

        fun onImageAvailable() {
            frameSignals.trySend(Unit)
        }

        private suspend fun absorb(img: Image) = absorbMutex.withLock {
            // A streamed frame supersedes any held one.
            pending?.close()
            pending = null
            absorbHeld(img)
        }

        /** Copies [img] into `cached` and notifies subscribers; caller holds absorbMutex. */
        private suspend fun absorbHeld(img: Image) {
            if (USE_HARDWARE_BUFFER) absorbHardware(img) else absorbLocked(img)

            // Listeners must be non-blocking.
            for (l in subscribers) {
                try {
                    l.onFrame()
                } catch (_: Throwable) {
                }
            }
        }

        /**
         * Copies through the HardwareBuffer on the GPU instead of CPU-locking
         * the image. Locking it (Image.getPlanes) leaks one sync_file fd per
         * frame on some gralloc implementations (API 36 and 37 emulators,
         * with -gpu host and SwiftShader alike: ~60/s, so the daemon hit
         * EMFILE after ~9 min and stalled). The lock alone leaks, with or
         * without CPU usage flags on the reader; closing Image.getFence()
         * ourselves doesn't stop it.
         */
        @TargetApi(Build.VERSION_CODES.Q)
        private suspend fun absorbHardware(img: Image) {
            val hb = img.hardwareBuffer ?: return
            val frame = hb.use { hb ->
                val hw = Bitmap.wrapHardwareBuffer(hb, ColorSpace.get(ColorSpace.Named.SRGB)) ?: return
                try { hw.copy(Bitmap.Config.ARGB_8888, false) } finally { hw.recycle() }
            } ?: return
            // A fresh bitmap per frame; readers only touch `cached` under
            // frameMutex, so the previous one can be freed right away.
            frameMutex.withLock {
                cached?.recycle()
                cached = frame
                cachedRowPix = frame.width
                frameSeq++
            }
        }

        /**
         * API 28: no wrapHardwareBuffer, so lock and copy on the CPU. Rarely
         * runs: API 28 refuses shell a mirror VirtualDisplay (no
         * CAPTURE_VIDEO_OUTPUT), so screenshots there take another path.
         */
        private suspend fun absorbLocked(img: Image) {
            val p = img.planes[0]
            val rowPix = p.rowStride / max(1, p.pixelStride)
            val h = img.height

            // Resize the private scratch, then do the GPU-fence-blocking copy
            // (~16 ms on a vsync-locked producer) without holding frameMutex.
            val sc = scratch?.takeIf { scratchRowPix == rowPix && it.height == h }
                ?: Bitmap.createBitmap(rowPix, h, Bitmap.Config.ARGB_8888).also {
                    scratch?.recycle()
                    scratch = it
                    scratchRowPix = rowPix
                }
            sc.copyPixelsFromBuffer(p.buffer)

            frameMutex.withLock {
                val oldCached = cached
                val oldRowPix = cachedRowPix
                cached = scratch
                cachedRowPix = scratchRowPix
                scratch = oldCached // reuse previous cached as next scratch
                scratchRowPix = oldRowPix
                frameSeq++
            }
        }

        suspend fun close() {
            frameSignals.close()
            copier.cancel()
            absorbMutex.withLock {
                pending?.close()
                pending = null
            }
            try {
                reader.setOnImageAvailableListener(null, null)
            } catch (_: Throwable) {
            }
            display.close()
            try {
                reader.close()
            } catch (_: Throwable) {
            }
            absorbMutex.withLock {
                frameMutex.withLock {
                    cached?.recycle()
                    cached = null
                    scratch?.recycle()
                    scratch = null
                }
            }
        }

        companion object {
            suspend fun create(dm: DisplayManager, sourceSize: Point, targetLongEdge: Int): Mirror {
                // The display as it is turned now: a SurfaceControl mirror
                // (SDK < 34) keeps this orientation, see mirrorAt.
                val now = MirrorDisplay.currentSize(dm)
                val srcW = if (now.x > 0) now.x else sourceSize.x
                val srcH = if (now.y > 0) now.y else sourceSize.y

                val longEdge = max(srcW, srcH)
                var scale = targetLongEdge.toFloat() / longEdge
                if (scale > 1f) scale = 1f
                val outW = max(1, (srcW * scale).roundToInt())
                val outH = max(1, (srcH * scale).roundToInt())

                val reader = if (USE_HARDWARE_BUFFER)
                    // GPU_SAMPLED_IMAGE is what Bitmap.wrapHardwareBuffer needs.
                    ImageReader.newInstance(outW, outH, PixelFormat.RGBA_8888, 3,
                        HardwareBuffer.USAGE_CPU_READ_OFTEN or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
                else ImageReader.newInstance(outW, outH, PixelFormat.RGBA_8888, 3)
                // Frame-available callbacks arrive on the main looper; the pixel
                // copy (blocks on the GPU fence) runs on the Work pool.
                val handler = mainHandler

                // Build the mirror shell so we can register the listener before
                // the VirtualDisplay starts producing frames.
                val holder = arrayOfNulls<Mirror>(1)
                reader.setOnImageAvailableListener({
                    val mr = holder[0]
                    mr?.onImageAvailable()
                }, handler)

                val display = try {
                    withContext(Loop.Blocking) { MirrorDisplay.open(dm, "mobax-mirror-${outW}x$outH", outW, outH, reader.surface) }
                } catch (t: Throwable) {
                    reader.close()
                    throw t
                }

                val m = Mirror(reader, display, outW, outH)
                holder[0] = m

                // Wait up to 1500 ms for the first frame so the very first capture
                // has data. On an idle source the compositor may delay the initial
                // mirror frame; the listener still wakes us as soon as it arrives.
                val deadline = System.nanoTime() + 1500000000L
                while (System.nanoTime() < deadline) {
                    if (m.withFrame { bmp, _ -> bmp != null }) return m
                    // Also try a direct pull — sometimes the listener doesn't fire
                    // for the very first frame but the queue has it.
                    val img = reader.acquireLatestImage()
                    if (img != null) {
                        img.use { img ->
                            m.absorb(img)
                        }
                        return m
                    }
                    delay(15.milliseconds)
                }
                return m
            }
        }
    }

    companion object {
        private const val JPEG_DEFAULT_Q = 80

        private const val MAX_CACHED_MIRRORS = 4
        /** A mirror unused this long, and held by no stream, is closed. */
        private const val IDLE_MS = 30_000L
        /** BURST screenshots within BURST_MS make a mirror worth its upkeep. */
        private const val BURST = 3
        private const val BURST_MS = 5_000L

        /** Bitmap.wrapHardwareBuffer and ImageReader usage flags need API 29. */
        private val USE_HARDWARE_BUFFER = Build.VERSION.SDK_INT >= 29

        @Throws(Exception::class)
        private fun initDisplayManager(): DisplayManager? {
            // Android 14+ rejects createVirtualDisplay when the Context's
            // op-package name doesn't map to the calling UID ("packageName
            // must match the calling uid"): [ctx] is our uid's package.
            Logx.i("screenshot: display ctx op=${ctx.opPackageName}")
            return ctx.getSystemService(DisplayManager::class.java)
        }

        /** Walk `dumpsys window windows` for the first visible window
         * with FLAG_SECURE in its `fl=` line. Returns the window's
         * short name (e.g. `com.bank.app/.LoginActivity`) or null.  */
        private fun findSecureWindow(): String? {
            try {
                val dump = Shell.runBlocking("dumpsys window windows").out
                BufferedReader(dump.reader()).use { r ->
                    var currentWin: String? = null
                    var line: String?
                    while ((r.readLine().also { line = it }) != null) {
                        val t = line!!.trim { it <= ' ' }
                        if (t.startsWith("Window #")) {
                            val curly = t.indexOf('{')
                            val closeBrace = t.indexOf('}', curly)
                            if (curly in 0..<closeBrace) {
                                val inside = t.substring(curly + 1, closeBrace)
                                val sp = inside.lastIndexOf(' ')
                                currentWin = if (sp >= 0)
                                    inside.substring(sp + 1)
                                else
                                    inside
                            }
                        } else if (t.startsWith("fl=") && containsToken(t, "SECURE")) {
                            return currentWin ?: "unknown"
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            return null
        }

        /** Whole-token match against a space-separated flags line.  */
        private fun containsToken(flagsLine: String, token: String): Boolean {
            for (tok in flagsLine.substring(3).split(" ".toRegex()).dropLastWhile { it.isEmpty() }
                .toTypedArray()) {
                if (token == tok) return true
            }
            return false
        }

        /**
         * [rect] in screen coordinates cut from [frame] (its first [frameW]×[frameH]
         * pixels show the [screenW]×[screenH] screen), scaled down to [fit] on
         * its long side, encoded.
         */
        fun encodeRegion(
            frame: Bitmap, frameW: Int, frameH: Int, rect: android.graphics.Rect,
            screenW: Int, screenH: Int, fit: Int, format: String?, quality: Int,
        ): ByteArray {
            val sx = frameW.toFloat() / screenW.coerceAtLeast(1)
            val sy = frameH.toFloat() / screenH.coerceAtLeast(1)
            val l = (rect.left * sx).roundToInt().coerceIn(0, frameW)
            val t = (rect.top * sy).roundToInt().coerceIn(0, frameH)
            val r = (rect.right * sx).roundToInt().coerceIn(0, frameW)
            val b = (rect.bottom * sy).roundToInt().coerceIn(0, frameH)
            require(r > l && b > t) { "region off screen: $rect" }
            val part = Bitmap.createBitmap(frame, l, t, r - l, b - t)
            val long = max(part.width, part.height)
            val out = if (long > fit) {
                val s = fit.toFloat() / long
                Bitmap.createScaledBitmap(part, max(1, (part.width * s).roundToInt()), max(1, (part.height * s).roundToInt()), true)
            } else part
            try {
                return encode(out, format, quality)
            } finally {
                if (out !== part) out.recycle()
                part.recycle()
            }
        }

        private fun encode(bmp: Bitmap, format: String?, quality: Int): ByteArray {
            val baos = ByteArrayOutputStream(64 * 1024)
            val cf: CompressFormat = compressFormat(format)
            bmp.compress(cf, if (cf == CompressFormat.PNG) 100 else quality, baos)
            return baos.toByteArray()
        }

        private fun isPng(format: String?): Boolean {
            return "png".equals(format, ignoreCase = true)
        }

        private fun compressFormat(format: String?): CompressFormat {
            if (isPng(format)) return CompressFormat.PNG
            if ("webp".equals(format, ignoreCase = true)) {
                return try {
                    CompressFormat.valueOf("WEBP_LOSSY")
                } catch (_: IllegalArgumentException) {
                    CompressFormat.valueOf("WEBP")
                }
            }
            return CompressFormat.JPEG
        }

        private fun clampQuality(q: Int): Int {
            if (q <= 0) return JPEG_DEFAULT_Q
            if (q > 100) return 100
            return q
        }

        private fun lookupSourceSize(): Point {
            try {
                val d = checkNotNull(
                    ctx.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
                ) { "no default display" }
                val p = Point()
                @Suppress("DEPRECATION") // WindowMetrics needs API 30 and a window context
                d.getRealSize(p)
                return p
            } catch (_: Throwable) {
                return Point(0, 0)
            }
        }
    }
}
