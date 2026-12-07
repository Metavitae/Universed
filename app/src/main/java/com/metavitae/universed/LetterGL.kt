package com.metavitae.universed

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.SystemClock
import com.google.ar.core.Anchor
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CopyOnWriteArrayList
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One hidden letter of the phrase. [slot] = its place in the phrase (found letters show there, in any order). */
class Letter(val idx: Int, val ch: Char, val slot: Int, @Volatile var anchor: Anchor, val capM: Float, val yawDeg: Float,
             val onWall: Boolean, val color: FloatArray, val seed: Float) {
    @Volatile var found = false
    var tex = 0
    /** the glyph's width / its cap height (for the final line-up) */
    var adv = 0.7f
    /** the picture is this many cap heights tall (the glyph sits inside a square with room for its glow) */
    var quadPerCap = 2.5f
    /** where the baseline sits, from the picture's bottom, as a share of the picture */
    var baseUp = 0.3f
}

/**
 * Google AR picture with the phrase's letters hidden in the room.
 * - SCAN: the player turns a full circle; the phone collects real surfaces (tables, shelves, floor, walls) all around.
 * - The letters are placed in the phrase's order, left to right (clockwise), with uneven gaps, around the whole circle.
 * - HUNT: a tap on a letter finds it (one per turn; the game screen decides whose turn it is).
 * - REVEAL: every letter flies in front of the player and spells the phrase, lit gold.
 * The scan, steady depth hiding and camera colours are copied from Camufauna's Lab (read-only copy, Dec 6 2026).
 */
class LetterGL(private val a: Activity, private val ui: Ui) : GLSurfaceView.Renderer {
    interface Ui {
        fun scan(sectorsSeen: Int, places: Int)
        fun placed(ok: Boolean, count: Int)
        fun found(l: Letter)
        fun missed()
        fun tracking(ok: Boolean, why: String)
        fun revealDone()
    }

    enum class Mode { IDLE, SCAN, HIDDEN, HUNT, REVEAL }

    /** camo 0-1: how busy the camera picture is around the place (patterns, objects, edges); busy = a letter hides better */
    private class Spot(val pose: Pose, val wall: Boolean, val nx: Float, val nz: Float, val camo: Float)

    companion object {
        const val SECTORS = 12
        /** the middle of each depth band (near, mid, far), metres from where the scan started */
        val BAND_MID = floatArrayOf(1.0f, 2.2f, 3.8f)
        /** own colours for Easy/Medium (bright party colours) */
        val COLORS = listOf(floatArrayOf(1f, 0.36f, 0.33f), floatArrayOf(0.2f, 0.82f, 0.78f), floatArrayOf(1f, 0.82f, 0.2f),
            floatArrayOf(0.62f, 0.45f, 1f), floatArrayOf(0.55f, 0.9f, 0.3f), floatArrayOf(1f, 0.55f, 0.85f))
    }

    val view: GLSurfaceView = GLSurfaceView(a).apply {
        preserveEGLContextOnPause = true; setEGLContextClientVersion(2); setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        setRenderer(this@LetterGL); renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
    }

    private var session: Session? = null
    var failed: String? = null; private set
    var depthOn = false; private set
    @Volatile var shaderError: String? = null
    @Volatile var mode = Mode.IDLE
    @Volatile var blend = 0.35f

    val letters = CopyOnWriteArrayList<Letter>()
    @Volatile private var tap: FloatArray? = null
    /** false between turns and after this turn's find: taps do nothing */
    @Volatile var tapsOn = false
    fun tapAt(x: Float, y: Float) { tap = floatArrayOf(x, y) }

    // what the next placing uses (set by the game screen, used on the GL thread)
    class Order(val phrase: String, val font: String)
    @Volatile private var placeAsk: Order? = null
    fun place(o: Order) { placeAsk = o }
    @Volatile private var scanAsk = false
    /** a new scan: a fresh circle from where the player stands now */
    fun startScan() { scanAsk = true }
    @Volatile private var revealAsk = false
    fun reveal() { revealAsk = true }
    @Volatile private var clearAsk = false
    fun clearLetters() { clearAsk = true }

    // the scan (GL thread), kept between rounds in the same room
    private val spots = ArrayList<Spot>()
    private val sectorSeen = BooleanArray(SECTORS)
    /** founder 2026-12-07: map the whole circle first, then choose. A slice is done when it has places, or after a few seconds of looking at it (nothing to hide on) */
    private val sectorSpots = IntArray(SECTORS)
    private val sectorTime = LongArray(SECTORS)
    private var lastScanT = 0L
    private fun spotSector(x: Float, z: Float) = (norm(atan2(x - originX, -(z - originZ)) - startHeading) / (2 * PI.toFloat()) * SECTORS).toInt().coerceIn(0, SECTORS - 1)
    private var originX = 0f; private var originZ = 0f; private var startHeading = 0f; private var haveOrigin = false
    val placeCount get() = spots.size
    val sectorsSeen get() = sectorSeen.count { it }
    private var scanFrame = 0

    // GL
    private var camTex = 0; private var camProg = 0; private var letProg = 0; private var depthTex = 0; private var guideTex = 0
    private val loc = HashMap<String, Int>()
    private var w = 1; private var h = 1
    @Volatile private var geoSet = false
    private val quad: FloatBuffer = buf(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val unit: FloatBuffer = buf(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
    private val camUvBuf: FloatBuffer = buf(FloatArray(8))
    private val camUv = FloatArray(8)
    private val viewM = FloatArray(16); private val proj = FloatArray(16); private val vp = FloatArray(16)
    private val modelM = FloatArray(16)
    private var lastTrackOk = true
    private val t0 = SystemClock.uptimeMillis()

    fun resume(): Boolean {
        if (session == null) {
            try {
                session = Session(a).also { s ->
                    val c = Config(s)
                    c.focusMode = Config.FocusMode.AUTO
                    c.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                    c.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                    c.lightEstimationMode = Config.LightEstimationMode.DISABLED
                    c.instantPlacementMode = Config.InstantPlacementMode.DISABLED
                    depthOn = s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
                    c.depthMode = if (depthOn) Config.DepthMode.AUTOMATIC else Config.DepthMode.DISABLED
                    s.configure(c)
                    Diary.note("Google AR started · depth ${if (depthOn) "ON" else "not supported"}")
                }
            } catch (e: Exception) { failed = e.javaClass.simpleName; Diary.note("Google AR failed to start: $failed"); return false }
            geoSet = false
        }
        try { session?.resume() } catch (e: Exception) { failed = e.javaClass.simpleName; Diary.note("Google AR failed to resume: $failed"); return false }
        view.onResume()
        return true
    }
    fun pause() { view.onPause(); session?.pause() }
    fun close() { session?.close(); session = null }

    // ------------------------------------------------------------------ GL setup
    override fun onSurfaceCreated(g: GL10?, c: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        val t = IntArray(3); GLES20.glGenTextures(3, t, 0)
        camTex = t[0]; depthTex = t[1]; guideTex = t[2]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, depthTex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        upload(guideTex, guideBitmap())
        camProg = program(
            "attribute vec2 p; attribute vec2 t; varying vec2 v; void main(){ v=t; gl_Position=vec4(p,0.0,1.0); }",
            "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 v; uniform samplerExternalOES s; void main(){ gl_FragColor=vec4(texture2D(s,v).rgb,1.0); }")
        letProg = program(asset("shaders/letter.vert"), asset("shaders/letter.frag"))
        loc.clear()
        // a new GL context: the letters' pictures must be made again
        for (l in letters) l.tex = 0
        texFont = ""
    }

    override fun onSurfaceChanged(g: GL10?, width: Int, height: Int) { w = width; h = height; GLES20.glViewport(0, 0, w, h); geoSet = false }

    // ------------------------------------------------------------------ every frame
    private var spT0 = 0L; private var spFrames = 0; private var spWorst = 0L; private var spLast = 0L
    private fun speedMeter() {
        val now = SystemClock.uptimeMillis()
        if (mode != Mode.HUNT && mode != Mode.REVEAL) { spT0 = 0L; return }
        if (spT0 == 0L) { spT0 = now; spFrames = 0; spWorst = 0L; spLast = now; return }
        spFrames++; spWorst = max(spWorst, now - spLast); spLast = now
        if (now - spT0 >= 10_000) {
            Diary.note("SPEED ${letters.size} letters · %.0f fps · slowest frame $spWorst ms".format(spFrames * 1000f / (now - spT0)))
            spT0 = now; spFrames = 0; spWorst = 0L
        }
    }

    override fun onDrawFrame(g: GL10?) {
        speedMeter()
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        try {
            if (!geoSet) { @Suppress("DEPRECATION") s.setDisplayGeometry(a.windowManager.defaultDisplay.rotation, w, h); geoSet = true }
            s.setCameraTextureName(camTex)
            val frame = s.update()
            if (frame.hasDisplayGeometryChanged()) {
                quad.position(0); camUvBuf.position(0)
                frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quad, Coordinates2d.TEXTURE_NORMALIZED, camUvBuf)
                camUvBuf.position(0); camUvBuf.get(camUv); camUvBuf.position(0)
            }
            if (frame.timestamp == 0L) return
            drawCamera()
            val cam = frame.camera
            val ok = cam.trackingState == TrackingState.TRACKING
            if (ok != lastTrackOk) {
                lastTrackOk = ok
                val why = if (ok) "" else cam.trackingFailureReason.name
                Diary.note(if (ok) "tracking back" else "tracking lost: $why"); ui.tracking(ok, why)
            }
            val haveDepth = depthOn && uploadDepth(frame)
            cam.getViewMatrix(viewM, 0); cam.getProjectionMatrix(proj, 0, 0.05f, 60f)
            Matrix.multiplyMM(vp, 0, proj, 0, viewM, 0)
            val eye = cam.displayOrientedPose

            if (clearAsk) { clearAsk = false; clearNow() }
            if (scanAsk && ok) { scanAsk = false; newScan(eye) }
            if (mode == Mode.SCAN && ok) collect(frame, eye)
            // founder Dec 6 (first play): keep finding new places while playing, like Camufauna, so later rounds hide in new spots
            if (mode == Mode.HUNT && ok) collect(frame, eye, hunting = true)
            placeAsk?.let { o -> if (ok) { placeAsk = null; placeNow(o) } }
            if (revealAsk) { revealAsk = false; startReveal(eye) }
            tap?.let { t -> tap = null; handleTap(t[0], t[1]) }

            drawLetters(eye, haveDepth)
        } catch (e: Exception) {
            Diary.note("frame error: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    // ------------------------------------------------------------------ the scan: a full circle
    private fun heading(p: Pose): Float {
        val z = p.zAxis   // the camera looks along -z
        return atan2(-z[0], z[2])   // 0 = the direction it faced, growing when turning right (clockwise seen from above)
    }
    private fun norm(a: Float): Float { var x = a % (2 * PI.toFloat()); if (x < 0) x += 2 * PI.toFloat(); return x }

    private fun newScan(eye: Pose) {
        spots.clear(); sectorSeen.fill(false); sectorSpots.fill(0); sectorTime.fill(0L); lastScanT = 0L
        originX = eye.tx(); originZ = eye.tz(); startHeading = heading(eye); haveOrigin = true
        mode = Mode.SCAN
        Diary.note("scan started at x %.2f z %.2f".format(originX, originZ))
    }

    private fun collect(frame: Frame, eye: Pose, hunting: Boolean = false) {
        if (hunting) { if (++scanFrame % 12 == 0) probe(frame, eye); return }
        val sec = (norm(heading(eye) - startHeading) / (2 * PI.toFloat()) * SECTORS).toInt().coerceIn(0, SECTORS - 1)
        val now = SystemClock.uptimeMillis()
        if (lastScanT > 0) sectorTime[sec] += (now - lastScanT).coerceAtMost(100)
        lastScanT = now
        val before = sectorsSeen; val n0 = spots.size
        if (++scanFrame % 3 == 0) probe(frame, eye)
        for (k in 0 until SECTORS) if (!sectorSeen[k] && (sectorSpots[k] >= 3 || sectorTime[k] >= 4000)) sectorSeen[k] = true
        if (spots.size != n0 || sectorsSeen != before) ui.scan(sectorsSeen, spots.size)
    }

    /** a 5 x 7 grid of the screen: real surfaces 0.6-5 m away become places a letter can hide */
    private fun probe(frame: Frame, eye: Pose) {
        val before = spots.size
        var img: android.media.Image? = null; var triedImg = false
        try {
        for (gx in 0 until 5) for (gy in 0 until 7) {
            val x = w * (0.1f + 0.8f * gx / 4f); val y = h * (0.12f + 0.76f * gy / 6f)
            val hit = frame.hitTest(x, y).firstOrNull { r ->
                val pl = r.trackable as? Plane ?: return@firstOrNull false
                pl.trackingState == TrackingState.TRACKING && pl.isPoseInPolygon(r.hitPose) &&
                    ((pl.type == Plane.Type.HORIZONTAL_UPWARD_FACING && pl.extentX * pl.extentZ >= 0.04f) ||
                     (pl.type == Plane.Type.VERTICAL && pl.extentX * pl.extentZ >= 0.09f))
            } ?: continue
            val p = hit.hitPose
            val d = dist(p.tx() - eye.tx(), p.ty() - eye.ty(), p.tz() - eye.tz())
            if (d < 0.6f || d > 5f) continue
            if (spots.any { dist(it.pose.tx() - p.tx(), it.pose.ty() - p.ty(), it.pose.tz() - p.tz()) < 0.25f }) continue
            if (spots.size >= 500) continue
            val wall = (hit.trackable as Plane).type == Plane.Type.VERTICAL
            val ny = p.yAxis   // a plane's hit pose: y = the surface's outward direction
            if (!triedImg) { triedImg = true; img = runCatching { frame.acquireCameraImage() }.getOrNull() }
            val camo = img?.let { runCatching { busy(it, frame, x, y) }.getOrNull() } ?: 0.3f
            spots.add(Spot(p, wall, ny[0], ny[2], camo))
            if (haveOrigin) sectorSpots[spotSector(p.tx(), p.tz())]++
        }
        } finally { img?.close() }
        if (mode == Mode.HUNT && spots.size > before) { huntNew += spots.size - before }
    }
    private val vIn = FloatArray(2); private val vOut = FloatArray(2)
    /** how busy the picture is around a screen point: brightness spread + edges in a small patch of the camera image (0 plain, 1 busy) */
    private fun busy(img: android.media.Image, frame: Frame, x: Float, y: Float): Float {
        vIn[0] = x; vIn[1] = y
        frame.transformCoordinates2d(Coordinates2d.VIEW, vIn, Coordinates2d.IMAGE_PIXELS, vOut)
        val pl = img.planes[0]; val buf = pl.buffer; val rs = pl.rowStride; val ps = pl.pixelStride
        val cx = vOut[0].toInt(); val cy = vOut[1].toInt(); val r = max(12, img.width / 32); val st = max(2, r / 6)
        var sum = 0.0; var sum2 = 0.0; var edge = 0.0; var cnt = 0
        var dy = -r
        while (dy <= r) {
            val py = (cy + dy).coerceIn(0, img.height - 1); var prev = -1; var dx = -r
            while (dx <= r) {
                val px = (cx + dx).coerceIn(0, img.width - 1)
                val v = buf.get(py * rs + px * ps).toInt() and 0xff
                sum += v; sum2 += v * v; cnt++
                if (prev >= 0) edge += abs(v - prev)
                prev = v; dx += st
            }
            dy += st
        }
        if (cnt == 0) return 0.3f
        val mean = sum / cnt; val sd = sqrt(max(0.0, sum2 / cnt - mean * mean))
        val e = edge / cnt
        return (0.5 * (sd / 40.0).coerceAtMost(1.0) + 0.5 * (e / 18.0).coerceAtMost(1.0)).toFloat()
    }
    /** places found while playing this round (written to the diary when the next round hides) */
    private var huntNew = 0
    /** where the last round's letters were: the next round avoids them */
    private val lastSpots = ArrayList<FloatArray>()

    // ------------------------------------------------------------------ placing the phrase
    private fun placeNow(o: Order) {
        clearNow()
        if (!haveOrigin) { ui.placed(false, 0); return }
        val upper = o.phrase.uppercase()
        val slots = upper.indices.filter { upper[it].isLetter() }
        val n = slots.size
        if (spots.size < n) { Diary.note("place: only ${spots.size} places for $n letters"); ui.placed(false, 0); return }
        // founder 2026-12-07: spread over the WHOLE circle (not where the camera looked longest), no clusters, at mixed depths,
        // and in the places that hide a letter best (a busy picture around it).
        // Directions are 5° bins; only bins that have places count, so a bare doorway takes no letter and a long look adds nothing.
        // The letters are spaced evenly over those bins, clockwise from a random one; each letter takes the best place in its own
        // stretch, never closer than 0.9 m to another letter (relaxed only if the room is too small).
        val azOf = { sp: Spot -> norm(atan2(sp.pose.tx() - originX, -(sp.pose.tz() - originZ)) - startHeading) }
        val depthOf = { c: Spot -> dist(c.pose.tx() - originX, 0f, c.pose.tz() - originZ) }
        val depthBand = { c: Spot -> val d = depthOf(c); if (d < 1.5f) 0 else if (d < 3f) 1 else 2 }
        val bands = IntArray(n) { it % 3 }.also { b -> for (k in b.indices.reversed()) { val r = (Math.random() * (k + 1)).toInt().coerceAtMost(k); val t = b[k]; b[k] = b[r]; b[r] = t } }
        val BINS = 72
        val binOf = { sp: Spot -> (azOf(sp) / (2 * PI.toFloat()) * BINS).toInt().coerceIn(0, BINS - 1) }
        val occ = (0 until BINS).filter { b -> spots.any { binOf(it) == b } }
        val rot = (Math.random() * occ.size).toInt().coerceAtMost(occ.size - 1)
        val ring = occ.indices.map { occ[(it + rot) % occ.size] }   // occupied directions, clockwise from a random one
        val step = ring.size.toFloat() / n
        val used = ArrayList<Spot>()
        val order = ArrayList<Spot>()
        val near = { c: Spot, sep: Float -> used.any { u -> dist(u.pose.tx() - c.pose.tx(), u.pose.ty() - c.pose.ty(), u.pose.tz() - c.pose.tz()) < sep } }
        val wasLast = { c: Spot -> lastSpots.any { q -> dist(q[0] - c.pose.tx(), q[1] - c.pose.ty(), q[2] - c.pose.tz()) < 0.3f } }
        for (i in 0 until n) {
            val from = (i * step).toInt(); val to = max(from + 1, ((i + 1) * step).toInt())
            val stretch = ring.subList(from, min(to, ring.size)).toSet()
            val band = bands[i]
            var pick: Spot? = null
            for (sep in floatArrayOf(0.9f, 0.6f, 0.35f)) {
                // first its own stretch, then a bit wider either side
                for (widen in 0..2) {
                    val lo = from - widen * max(1, step.toInt()); val hi = to + widen * max(1, step.toInt())
                    val dirs = if (widen == 0) stretch else (lo until hi).map { ring[((it % ring.size) + ring.size) % ring.size] }.toSet()
                    pick = spots.filter { c -> c !in used && binOf(c) in dirs && !near(c, sep) }.maxByOrNull { c ->
                        3f * c.camo +
                            (if (depthBand(c) == band) 1.5f else -0.6f * abs(depthOf(c) - BAND_MID[band])) +
                            (if (wasLast(c)) -2f else 0f) +
                            0.6f * Math.random().toFloat()
                    }
                    if (pick != null) break
                }
                if (pick != null) break
            }
            if (pick == null) break
            used.add(pick); order.add(pick)
        }
        if (order.size < n) { Diary.note("place: only ${order.size} usable places for $n letters"); ui.placed(false, 0); return }
        Diary.note("place: ${spots.size} places known (${huntNew} found while playing) · ${occ.size} of $BINS directions have places · camo avg %.2f, picked avg %.2f"
            .format(spots.map { it.camo }.average(), order.map { it.camo }.average())); huntNew = 0
        val typeface = runCatching { Typeface.createFromAsset(a.assets, "fonts/${o.font}") }.getOrDefault(Typeface.DEFAULT_BOLD)
        for (i in 0 until n) {
            val best = order[i]
            val tgt = azOf(best)
            val p = best.pose
            // size: a style choice per letter, 12-34 cm tall (founder Dec 6: size = style only)
            val cap = 0.12f + 0.22f * Math.random().toFloat()
            val yaw: Float; val pos: FloatArray
            if (best.wall) {
                yaw = Math.toDegrees(atan2(best.nx, best.nz).toDouble()).toFloat()
                pos = floatArrayOf(p.tx() + best.nx * 0.01f, p.ty(), p.tz() + best.nz * 0.01f)
            } else {
                yaw = Math.toDegrees(atan2(originX - p.tx(), originZ - p.tz()).toDouble()).toFloat() + (Math.random().toFloat() - 0.5f) * 30f
                pos = floatArrayOf(p.tx(), p.ty(), p.tz())
            }
            val anchor = runCatching { session?.createAnchor(Pose.makeTranslation(pos[0], pos[1], pos[2])) }.getOrNull()
                ?: run { Diary.note("place: no pin for letter ${i + 1}"); ui.placed(false, 0); clearNow(); return }
            val l = Letter(i, upper[slots[i]], slots[i], anchor, cap, yaw, best.wall, COLORS[i % COLORS.size], Math.random().toFloat())
            makeGlyph(l, typeface)
            letters.add(l)
            val dEye = dist(p.tx() - originX, 0f, p.tz() - originZ)
            Diary.note("letter ${i + 1} '${l.ch}' on ${if (best.wall) "a wall" else "a surface"} · ${listOf("near", "mid", "far")[depthBand(best)]} %.1f m from the middle · %.0f cm tall · at %.0f° · camo %.2f".format(dEye, cap * 100, tgt * 180 / PI, best.camo))
        }
        lastSpots.clear(); used.forEach { lastSpots.add(floatArrayOf(it.pose.tx(), it.pose.ty(), it.pose.tz())) }
        texFont = o.font
        mode = Mode.HIDDEN
        ui.placed(true, n)
    }

    private var texFont = ""
    /** the glyph as a white picture with room around it for the glow; measures where its baseline is */
    private fun makeGlyph(l: Letter, tf: Typeface) {
        val S = 256
        val bmp = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = tf; color = Color.WHITE; textSize = 140f; textAlign = Paint.Align.LEFT }
        val capR = Rect(); p.getTextBounds("H", 0, 1, capR)
        val capPx = capR.height().coerceAtLeast(1).toFloat()
        val r = Rect(); p.getTextBounds(l.ch.toString(), 0, 1, r)
        // fit the glyph (accents included) into about 60% of the square
        val k = min(1f, min(S * 0.6f / max(r.width(), 1), S * 0.6f / max(r.height(), 1)))
        p.textSize = 140f * k
        p.getTextBounds(l.ch.toString(), 0, 1, r)
        val cap = capPx * k
        val x = (S - r.width()) / 2f - r.left
        val base = (S + cap) / 2f   // the cap height sits in the middle; accents rise above it
        c.drawText(l.ch.toString(), x, base, p)
        l.quadPerCap = S / cap
        l.baseUp = (S - base) / S
        l.adv = (r.width() / cap).coerceIn(0.3f, 1.6f)
        val ids = IntArray(1); GLES20.glGenTextures(1, ids, 0); l.tex = ids[0]
        upload(l.tex, bmp)
    }

    private fun upload(tex: Int, bmp: Bitmap) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
        bmp.recycle()
    }

    private fun clearNow() {
        for (l in letters) { l.anchor.detach(); if (l.tex != 0) GLES20.glDeleteTextures(1, intArrayOf(l.tex), 0) }
        letters.clear(); flying = false; fly.clear()
        if (mode != Mode.SCAN) mode = Mode.IDLE
    }

    /** the marker beside the first and the last letter: Universed's magnifier (founder 2026-12-07: no guide character) */
    private fun guideBitmap(): Bitmap {
        val W = 256
        val b = Bitmap.createBitmap(W, W, Bitmap.Config.ARGB_8888); val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val cx = 104f; val cy = 104f; val r = 72f
        // handle (coral), then the cream ring, the night glass and a shine
        p.color = 0xFFFF5A4E.toInt(); p.strokeWidth = 34f; p.strokeCap = Paint.Cap.ROUND
        c.drawLine(cx + r * 0.72f, cy + r * 0.72f, 226f, 226f, p)
        p.style = Paint.Style.FILL; p.color = 0xFFFFF4E6.toInt(); c.drawCircle(cx, cy, r, p)
        p.color = 0xFF14101C.toInt(); c.drawCircle(cx, cy, r * 0.8f, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = 7f; p.color = 0xB3FFF4E6.toInt()
        c.drawArc(RectF(cx - r * 0.62f, cy - r * 0.62f, cx + r * 0.62f, cy + r * 0.62f), 200f, 55f, false, p)
        p.style = Paint.Style.FILL; p.color = 0xFFFFD25A.toInt(); c.drawCircle(cx, cy, r * 0.16f, p)
        return b
    }

    // ------------------------------------------------------------------ taps
    private fun handleTap(x: Float, y: Float) {
        if (mode != Mode.HUNT || !tapsOn) return
        var best: Letter? = null; var bestD = Float.MAX_VALUE
        for (l in letters) {
            if (l.found || l.anchor.trackingState == TrackingState.STOPPED) continue
            val pts = corners(l).map { toScreen(it) ?: return@map null }
            if (pts.any { it == null }) continue
            val xs = pts.map { it!![0] }; val ys = pts.map { it!![1] }
            val mx = (xs.max() - xs.min()) * 0.1f + 28f; val my = (ys.max() - ys.min()) * 0.1f + 28f
            if (x in (xs.min() - mx)..(xs.max() + mx) && y in (ys.min() - my)..(ys.max() + my)) {
                val d = abs(x - (xs.min() + xs.max()) / 2) + abs(y - (ys.min() + ys.max()) / 2)
                if (d < bestD) { bestD = d; best = l }
            }
        }
        if (best != null) { best.found = true; Diary.note("found letter ${best.idx + 1} '${best.ch}'"); ui.found(best) }
        else { Diary.note("tap: no letter there (%.0f,%.0f)".format(x, y)); ui.missed() }
    }

    // ------------------------------------------------------------------ the reveal: the letters gather in front of the player
    private var flying = false; private var flyStart = 0L
    private class Fly(val from: FloatArray, val fromYaw: Float, val fromCap: Float, val delay: Float, val lx: Float, val ly: Float)
    private val fly = HashMap<Int, Fly>()
    private var revCap = 0.05f; private var revDoneSent = false

    private fun startReveal(eye: Pose) {
        // lay the phrase out in lines of up to 12 characters (words kept whole)
        val sorted = letters.sortedBy { it.slot }
        val phraseLen = (sorted.maxOfOrNull { it.slot } ?: 0) + 1
        val bySlot = sorted.associateBy { it.slot }
        val lines = ArrayList<ArrayList<Int>>(); var cur = ArrayList<Int>()
        val text = CharArray(phraseLen) { i -> bySlot[i]?.ch ?: ' ' }
        // split into words by slots that hold no letter
        val words = ArrayList<List<Int>>(); var wd = ArrayList<Int>()
        for (i in 0 until phraseLen) { if (bySlot[i] != null) wd.add(i) else if (wd.isNotEmpty()) { words.add(wd); wd = ArrayList() } }
        if (wd.isNotEmpty()) words.add(wd)
        for (word in words) {
            if (cur.isNotEmpty() && cur.size + 1 + word.size > 12) { lines.add(cur); cur = ArrayList() }
            if (cur.isNotEmpty()) cur.add(-1)
            cur.addAll(word)
        }
        if (cur.isNotEmpty()) lines.add(cur)
        // widths in cap heights
        val widths = lines.map { ln -> ln.sumOf { s -> (if (s < 0) 0.45f else (bySlot[s]!!.adv + 0.18f)).toDouble() }.toFloat() }
        val maxW = widths.maxOrNull() ?: 1f
        revCap = min(0.07f, 0.4f / maxW)
        val lineH = revCap * 1.6f
        var order = 0
        lines.forEachIndexed { li, ln ->
            var x = -widths[li] / 2f
            val ly = ((lines.size - 1) / 2f - li) * lineH
            for (s in ln) {
                if (s < 0) { x += 0.45f; continue }
                val l = bySlot[s]!!
                val cx = (x + (l.adv + 0.18f) / 2f) * revCap
                val p = l.anchor.pose
                fly[l.idx] = Fly(floatArrayOf(p.tx(), p.ty(), p.tz()), l.yawDeg, l.capM, order * 0.09f, cx, ly)
                x += l.adv + 0.18f; order++
            }
        }
        Diary.note("reveal: ${letters.size} letters fly in, ${lines.size} line(s) · text ${String(text).trim()}")
        flying = true; flyStart = SystemClock.uptimeMillis(); revDoneSent = false
        mode = Mode.REVEAL
    }

    // ------------------------------------------------------------------ drawing
    private fun letterModel(l: Letter, eye: Pose): FloatArray {
        val f = if (flying) fly[l.idx] else null
        Matrix.setIdentityM(modelM, 0)
        if (f == null) {
            val p = l.anchor.pose
            val size = l.capM * l.quadPerCap
            Matrix.translateM(modelM, 0, p.tx(), p.ty(), p.tz())
            Matrix.rotateM(modelM, 0, l.yawDeg, 0f, 1f, 0f)
            // standing on a surface: the baseline on it; on a wall: centred on the spot
            val down = if (l.onWall) size * 0.5f else size * l.baseUp
            Matrix.translateM(modelM, 0, 0f, -down, 0f)
            Matrix.scaleM(modelM, 0, size, size, 1f)
            return modelM
        }
        val t = (SystemClock.uptimeMillis() - flyStart) / 1000f
        val k0 = ((t - f.delay) / 1.8f).coerceIn(0f, 1f)
        val k = k0 * k0 * (3 - 2 * k0)
        // in front of the player now: 0.75 m ahead, laid out level with the world
        val z = eye.zAxis
        val fx = -z[0]; val fy = -z[1]; val fz = -z[2]
        val hl = sqrt(fx * fx + fz * fz).coerceAtLeast(0.001f); val hx = fx / hl; val hz = fz / hl
        val rx = -hz; val rz = hx
        val bob = if (k0 >= 1f) 0.006f * sin(t * 1.6f + l.idx) else 0f
        val tx = eye.tx() + fx * 0.75f + rx * f.lx; val ty = eye.ty() + fy * 0.75f + f.ly + bob; val tz = eye.tz() + fz * 0.75f + rz * f.lx
        val arc = sin(k * PI.toFloat()) * 0.35f
        val px = f.from[0] + (tx - f.from[0]) * k; val py = f.from[1] + (ty - f.from[1]) * k + arc; val pz = f.from[2] + (tz - f.from[2]) * k
        val faceYaw = Math.toDegrees(atan2(-hx, -hz).toDouble()).toFloat()
        var dy = faceYaw - f.fromYaw; while (dy > 180) dy -= 360; while (dy < -180) dy += 360
        val yaw = f.fromYaw + dy * k + (1f - k) * k * 4f * 360f * (if (l.idx % 2 == 0) 1 else -1) * 0.25f
        val cap = f.fromCap + (revCap - f.fromCap) * k
        val size = cap * l.quadPerCap
        Matrix.translateM(modelM, 0, px, py, pz)
        Matrix.rotateM(modelM, 0, yaw, 0f, 1f, 0f)
        Matrix.translateM(modelM, 0, 0f, -size * (if (k >= 1f) 0.5f else l.baseUp + (0.5f - l.baseUp) * k), 0f)
        Matrix.scaleM(modelM, 0, size, size, 1f)
        if (!revDoneSent && t > f.delay + 1.9f && fly.values.all { t > it.delay + 1.9f }) { revDoneSent = true; ui.revealDone() }
        return modelM
    }

    private fun drawLetters(eye: Pose, haveDepth: Boolean) {
        if (mode != Mode.HUNT && mode != Mode.REVEAL) return
        if (letters.isEmpty()) return
        GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDepthMask(false)
        GLES20.glUseProgram(letProg)
        val u = { n: String -> loc.getOrPut(n) { GLES20.glGetUniformLocation(letProg, n) } }
        GLES20.glUniformMatrix4fv(u("uVP"), 1, false, vp, 0)
        GLES20.glUniformMatrix4fv(u("uView"), 1, false, viewM, 0)
        GLES20.glUniform2f(u("uC0"), camUv[0], camUv[1]); GLES20.glUniform2f(u("uC1"), camUv[2], camUv[3])
        GLES20.glUniform2f(u("uC2"), camUv[4], camUv[5]); GLES20.glUniform2f(u("uC3"), camUv[6], camUv[7])
        GLES20.glUniform1f(u("uTime"), (SystemClock.uptimeMillis() - t0) / 1000f)
        GLES20.glUniform1i(u("uGlyph"), 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex); GLES20.glUniform1i(u("uCam"), 2)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE3); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, depthTex); GLES20.glUniform1i(u("uDepth"), 3)
        val aq = GLES20.glGetAttribLocation(letProg, "q")
        unit.position(0); GLES20.glVertexAttribPointer(aq, 2, GLES20.GL_FLOAT, false, 0, unit); GLES20.glEnableVertexAttribArray(aq)

        // the magnifier marks the first and the last letter (not in the reveal)
        if (mode == Mode.HUNT) {
            val first = letters.minByOrNull { it.slot }; val last = letters.maxByOrNull { it.slot }
            for (l in listOfNotNull(first, if (last != first) last else null)) {
                if (l.anchor.trackingState == TrackingState.STOPPED) continue
                val p = l.anchor.pose
                val side = l.capM * l.quadPerCap * 0.3f + 0.12f
                val yr = Math.toRadians(l.yawDeg.toDouble())
                val gx = p.tx() + cos(yr).toFloat() * side * (if (l == first) -1 else 1)
                val gz = p.tz() - sin(yr).toFloat() * side * (if (l == first) -1 else 1)
                val gy = if (l.onWall) p.ty() - l.capM * 0.5f else p.ty()
                val faceYaw = Math.toDegrees(atan2(eye.tx() - gx, eye.tz() - gz).toDouble()).toFloat()
                Matrix.setIdentityM(modelM, 0); Matrix.translateM(modelM, 0, gx, gy, gz); Matrix.rotateM(modelM, 0, faceYaw, 0f, 1f, 0f)
                Matrix.scaleM(modelM, 0, 0.2f, 0.2f, 1f)
                GLES20.glUniformMatrix4fv(u("uModel"), 1, false, modelM, 0)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, guideTex)
                GLES20.glUniform1f(u("uTexColor"), 1f); GLES20.glUniform1f(u("uAlpha"), 1f)
                GLES20.glUniform1f(u("uDepthOn"), if (haveDepth) 1f else 0f)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            }
        }
        GLES20.glUniform1f(u("uTexColor"), 0f)
        for (l in letters) {
            if (l.tex == 0 || (!flying && l.anchor.trackingState == TrackingState.STOPPED)) continue
            GLES20.glUniformMatrix4fv(u("uModel"), 1, false, letterModel(l, eye), 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, l.tex)
            val lit = l.found || mode == Mode.REVEAL
            GLES20.glUniform1f(u("uBlend"), if (lit) 0f else blend)
            GLES20.glUniform3f(u("uColor"), l.color[0], l.color[1], l.color[2])
            GLES20.glUniform1f(u("uFound"), if (lit) 1f else 0f)
            GLES20.glUniform1f(u("uSeed"), l.seed)
            GLES20.glUniform1f(u("uAlpha"), 1f)
            GLES20.glUniform1f(u("uDepthOn"), if (haveDepth && !lit) 1f else 0f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        GLES20.glDisableVertexAttribArray(aq)
        GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDepthMask(true)
    }

    private fun corners(l: Letter): List<FloatArray> {
        val m = letterModel(l, Pose.IDENTITY).copyOf()
        return listOf(floatArrayOf(0f, 0f), floatArrayOf(1f, 0f), floatArrayOf(0f, 1f), floatArrayOf(1f, 1f)).map { q ->
            // the glyph fills about the middle 60% of its picture
            val qx = 0.2f + 0.6f * q[0]; val qy = 0.2f + 0.6f * q[1]
            val r = FloatArray(4); Matrix.multiplyMV(r, 0, m, 0, floatArrayOf(qx - 0.5f, qy, 0f, 1f), 0); r
        }
    }
    private fun toScreen(v: FloatArray): FloatArray? {
        val r = FloatArray(4); Matrix.multiplyMV(r, 0, vp, 0, floatArrayOf(v[0], v[1], v[2], 1f), 0)
        if (r[3] <= 0.01f) return null
        return floatArrayOf((r[0] / r[3] + 1f) / 2f * w, (1f - r[1] / r[3]) / 2f * h)
    }

    // ------------------------------------------------------------------ steady depth (copied from Camufauna 0.9.10, read-only copy)
    private var dMean = FloatArray(0); private var dDev = FloatArray(0); private var dEnc = ShortArray(0)
    private var dBuf: ByteBuffer? = null; private var lastDepthTs = 0L
    private fun uploadDepth(frame: Frame): Boolean {
        return try {
            frame.acquireDepthImage16Bits().use { img ->
                val p = img.planes[0]; val w = img.width; val h = img.height; val stride = p.rowStride
                val b = p.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                if (dMean.size != w * h) { dMean = FloatArray(w * h); dDev = FloatArray(w * h) { 300f }; dEnc = ShortArray(w * h)
                    dBuf = ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.LITTLE_ENDIAN) }
                if (img.timestamp != lastDepthTs) {
                    lastDepthTs = img.timestamp
                    for (y in 0 until h) for (x in 0 until w) {
                        val i = y * w + x
                        val r = (b.getShort(y * stride + x * 2).toInt() and 0xFFFF).toFloat()
                        var m = dMean[i]; var dv = dDev[i]
                        if (r <= 0f) { dv += 0.12f * (1000f - dv) }
                        else if (m <= 0f || abs(r - m) > 600f) { m = r; dv = 300f }
                        else { val df = abs(r - m); m += 0.12f * (r - m); dv += 0.12f * (df - dv) }
                        dMean[i] = m; dDev[i] = dv
                        val sure = m > 0f && dv < 40f + 0.04f * m
                        val mm = if (sure) m else if (r > 0f) r else 0f
                        dEnc[i] = (min(mm, 32767f).toInt() or (if (sure || mm == 0f) 0 else 0x8000)).toShort()
                    }
                    val ob = dBuf!!; ob.clear(); ob.asShortBuffer().put(dEnc); ob.position(0)
                }
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, depthTex)
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 2)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA, w, h, 0, GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, dBuf)
            }
            true
        } catch (e: Exception) { false }
    }

    // ------------------------------------------------------------------ helpers
    private fun drawCamera() {
        GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDepthMask(false)
        GLES20.glUseProgram(camProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(camProg, "s"), 0)
        val ap = GLES20.glGetAttribLocation(camProg, "p"); val at = GLES20.glGetAttribLocation(camProg, "t")
        quad.position(0); camUvBuf.position(0)
        GLES20.glVertexAttribPointer(ap, 2, GLES20.GL_FLOAT, false, 0, quad); GLES20.glEnableVertexAttribArray(ap)
        GLES20.glVertexAttribPointer(at, 2, GLES20.GL_FLOAT, false, 0, camUvBuf); GLES20.glEnableVertexAttribArray(at)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(ap); GLES20.glDisableVertexAttribArray(at)
        GLES20.glDepthMask(true)
    }
    private fun asset(name: String) = a.assets.open(name).bufferedReader().use { it.readText() }
    private fun dist(x: Float, y: Float, z: Float) = sqrt(x * x + y * y + z * z)
    private fun buf(f: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(f.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(f); position(0) }
    private fun program(vs: String, fs: String): Int {
        fun sh(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type); GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val okv = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, okv, 0)
            if (okv[0] == 0) { val log = GLES20.glGetShaderInfoLog(s); Diary.note("shader error: $log"); shaderError = log }
            return s
        }
        return GLES20.glCreateProgram().also { GLES20.glAttachShader(it, sh(GLES20.GL_VERTEX_SHADER, vs)); GLES20.glAttachShader(it, sh(GLES20.GL_FRAGMENT_SHADER, fs)); GLES20.glLinkProgram(it) }
    }
}
