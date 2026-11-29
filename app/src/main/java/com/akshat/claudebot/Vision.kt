package com.akshat.claudebot

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import kotlin.math.abs

/**
 * Cheap camera "bumpers" for the autopilot (runs on every autopilot frame, ~7 fps, 64x48 pixels):
 *
 * 1. Free floor ahead: the strip of floor right in front of the robot is the reference colour. For each image
 *    column we measure how far up the floor continues before something else (a wall, a chair leg, a door frame)
 *    starts. That gives how open the left / centre / right of the view is - including the front corners,
 *    which the narrow ultrasonic beam can't see.
 *
 * 2. Is the camera image mirrored? When the gyroscope says we turned left, the scene must slide right in a normal
 *    image. If it slides left, the image is mirrored. After enough turns we know for sure, and left/right
 *    (for following people and for the bumpers) is corrected automatically - no "flip" setting needed.
 */
class Vision(private val onMirrorLearned: (Boolean) -> Unit) {
    @Volatile var freeL = 1f; private set
    @Volatile var freeC = 1f; private set
    @Volatile var freeR = 1f; private set
    @Volatile var at = 0L; private set

    @Volatile var mirror = false
    private var prevProfile: FloatArray? = null
    private var prevTheta = 0.0
    private var votesMirrored = 0
    private var votesNormal = 0

    val fresh: Boolean get() = SystemClock.elapsedRealtime() - at < 700

    fun process(src: Bitmap, thetaRad: Double) {
        val w = 64
        val h = (64f * src.height / src.width).toInt().coerceIn(24, 96)
        val b = Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)

        learnMirror(px, w, h, thetaRad)

        // ---- reference floor colour: bottom 3 rows, middle third
        var rs = 0f; var gs = 0f; var bs = 0f; var n = 0
        for (y in h - 3 until h) for (x in w / 3 until 2 * w / 3) {
            val c = px[y * w + x]; rs += Color.red(c); gs += Color.green(c); bs += Color.blue(c); n++
        }
        rs /= n; gs /= n; bs /= n
        var dev = 0f
        for (y in h - 3 until h) for (x in w / 3 until 2 * w / 3) dev += dist(px[y * w + x], rs, gs, bs)
        dev /= n
        val thr = maxOf(22f, 2.5f * dev + 12f)

        // ---- for each column: how many rows up from the bottom still look like floor (1 miss allowed)
        // Doorways in this house have a dark granite strip across the floor. A thin band like that, with floor again
        // beyond it, is NOT an obstacle - the robot can drive over it. A doormat or a box is much thicker.
        val horizon = h * 0.5f
        val strip = maxOf(2, h / 12)                 // up to ~4 rows of "not floor" may be a threshold strip
        val free = FloatArray(w)
        for (x in 0 until w) {
            var rows = 0; var miss = 0
            var y = h - 1
            while (y >= 0) {
                if (dist(px[y * w + x], rs, gs, bs) < thr) {
                    if (miss > 0) rows += miss       // crossed a thin strip: count it as passable
                    rows++; miss = 0
                } else if (++miss > strip) break
                y--
            }
            free[x] = (rows / horizon).coerceIn(0f, 1f)
        }
        fun zone(a: Int, z: Int): Float { val s = free.copyOfRange(a, z).sorted(); return s[s.size / 4] }  // 25th percentile
        val l = zone(0, w / 3)
        val c = zone(w / 3, 2 * w / 3)
        val r = zone(2 * w / 3, w)
        if (mirror) { freeL = r; freeR = l } else { freeL = l; freeR = r }
        freeC = c
        at = SystemClock.elapsedRealtime()
    }

    private fun dist(c: Int, r: Float, g: Float, b: Float) =
        (abs(Color.red(c) - r) + abs(Color.green(c) - g) + abs(Color.blue(c) - b)) / 3f

    private fun learnMirror(px: IntArray, w: Int, h: Int, theta: Double) {
        val prof = FloatArray(w)
        for (x in 0 until w) {
            var s = 0f
            for (y in h / 4 until 3 * h / 4) { val c = px[y * w + x]; s += Color.red(c) + Color.green(c) + Color.blue(c) }
            prof[x] = s / (h / 2)
        }
        val prev = prevProfile
        val dTheta = Math.toDegrees(theta - prevTheta)
        prevProfile = prof; prevTheta = theta
        if (prev == null || abs(dTheta) < 3 || abs(dTheta) > 25) return
        // best horizontal shift s: content at prev[i] is now at prof[i+s]
        var best = 0; var bestErr = Float.MAX_VALUE; var zeroErr = 0f
        for (s in -12..12) {
            var e = 0f; var cnt = 0
            for (i in 0 until w) { val j = i + s; if (j in 0 until w) { e += abs(prev[i] - prof[j]); cnt++ } }
            e /= cnt
            if (s == 0) zeroErr = e
            if (e < bestErr) { bestErr = e; best = s }
        }
        if (best == 0 || bestErr > zeroErr * 0.8f) return               // not a clear slide
        // normal camera: turning left (theta up) slides the scene right (s > 0)
        if ((best > 0) == (dTheta > 0)) votesNormal++ else votesMirrored++
        val total = votesNormal + votesMirrored
        if (total >= 12) {
            val m = when {
                votesMirrored >= total * 0.8 -> true
                votesNormal >= total * 0.8 -> false
                else -> null
            }
            if (m != null && m != mirror) { mirror = m; onMirrorLearned(m) }
            if (total > 60) { votesNormal /= 2; votesMirrored /= 2 }     // keep learning, forget slowly
        }
    }
}
