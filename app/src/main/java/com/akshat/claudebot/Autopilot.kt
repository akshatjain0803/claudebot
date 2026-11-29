package com.akshat.claudebot

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * The robot's "spinal cord": fast movement modes that run on the phone, in parallel with Claude.
 *
 *  follow - sees people with an on-device detector (MediaPipe, ~8 fps) and drives after the nearest one,
 *           continuously. Waits when the person is close, carries on when they walk away,
 *           searches by turning when they're lost. Runs until told to stop.
 *  roam   - explores continuously. The head sweeps left/ahead/right while driving; it steers away from
 *           close sides, and when blocked it stops, scans 5 directions and takes the widest one.
 *           It remembers its recent moves and backs out the way it came when it's stuck.
 *
 * While moving it keeps a rough position estimate (dead reckoning from wheel commands) and reports
 * what the distance sensor hits, so the laptop can draw a map of the house.
 */
class Autopilot(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val camera: CameraSnap,
    private val drive: (String) -> Boolean,                  // send a firmware command over Bluetooth
    private val onEvent: (state: String, detail: String) -> Unit,
    private val onFace: (String) -> Unit,
    private val onMap: (JSONObject) -> Unit,                 // pose + new obstacle points, ~1/s
    private val heading: Heading,                            // phone gyroscope: which way we face
) {
    private var yaw0 = 0.0                                   // gyro yaw that means theta = 0
    private var yawSet = false
    val usingGyro: Boolean get() = heading.available && heading.fresh

    @Volatile var mode = "off"
        private set

    private companion object {
        const val MAX_FWD = 75          // the sensor can't keep up above this
        const val UNKNOWN_CM = 100      // what a "no echo" scan direction counts as
    }

    // settings (persisted by BodyController)
    var flip = false            // swap left/right if the robot turns the wrong way
    var speed = 65              // cruise wheel speed %
    var cmPerSecPerPct = 0.5f   // forward speed: cm/s per wheel-% (W60,60 ~ 30 cm/s)
    var degPerSecPerPct = 2.1f  // spin rate: deg/s per wheel-% (W60,-60 ~ 126 deg/s)

    /** Claude can nudge exploration: "left", "right", "straight", "back". Used at the next decision. */
    @Volatile var hint: String? = null

    // ---- eyes
    private data class Target(val cx: Float, val h: Float, val at: Long)
    @Volatile private var target: Target? = null
    @Volatile var peopleSeen = 0
        private set
    private var detector: ObjectDetector? = null
    private var detectorError: String? = null

    // ---- body senses (firmware v2.6: "T <ahead> <left> <right> <floorL><floorR>")
    @Volatile private var ahead = -1
    @Volatile private var aheadAt = 0L                    // when the last "T" telemetry arrived
    @Volatile private var leftCm = -1
    @Volatile private var rightCm = -1
    @Volatile private var bump: String? = null           // "edge" / "obstacle" / "side L" / "side R"
    @Volatile private var scanWaiter: CompletableDeferred<String>? = null

    // ---- position estimate (cm, radians; theta 0 = the way it faced when the map started)
    var x = 0.0
        private set
    var y = 0.0
        private set
    var theta = 0.0
        private set
    private var curL = 0
    private var curR = 0
    private var curSince = SystemClock.elapsedRealtime()
    private var lastIntegrate = SystemClock.elapsedRealtime()
    private val hits = JSONArray()
    private var lastMapSent = 0L

    // ---- recent moves, for backing out when stuck
    private data class Seg(val l: Int, val r: Int, val ms: Long)
    private val history = ArrayDeque<Seg>()

    private var job: Job? = null
    private var odoJob: Job? = null

    fun start(newMode: String) {
        if (newMode == mode) return
        stop(silent = true)
        if (newMode != "follow" && newMode != "roam") return
        if (!ensureDetector() && newMode == "follow") {
            onEvent("error", "person detector unavailable: $detectorError")
            return
        }
        mode = newMode
        target = null
        // Head sweep only while roaming. Following steers by the camera, so the ultrasonic head stays
        // pointed ahead, where the walls are (a sweeping head missed walls and made the robot shake).
        drive(if (newMode == "roam") "Q1" else "Q0")
        camera.addConsumer("autopilot", if (newMode == "follow") 8 else 3) { bmp -> detect(bmp) }
        if (odoJob == null) odoJob = scope.launch { odometryLoop() }
        job = scope.launch { if (newMode == "follow") followLoop() else roamLoop() }
        onEvent("started", newMode)
    }

    fun stop(silent: Boolean = false) {
        val was = mode
        job?.cancel()
        job = null
        camera.removeConsumer("autopilot")
        if (was != "off") {
            drive("W0,0"); setCurrent(0, 0); lastCmd = ""
            mode = "off"
            if (!silent) onEvent("stopped", was)
        }
    }

    /** Continue from where the laptop's saved map says we are (after an app restart). */
    fun restorePose(px: Double, py: Double, thetaDeg: Double) {
        x = px; y = py; theta = Math.toRadians(thetaDeg)
        yawSet = false                                         // re-anchor the gyro at the next reading
    }

    fun resetMap() {
        x = 0.0; y = 0.0; theta = 0.0
        yawSet = false
        synchronized(hits) { while (hits.length() > 0) hits.remove(0) }
        history.clear()
    }

    /** Lines from the robot. Returns true if the autopilot consumed it (don't bother Claude). */
    fun onRobotLine(line: String): Boolean {
        when {
            line.startsWith("T ") -> {
                val p = line.split(" ")
                ahead = p.getOrNull(1)?.toIntOrNull() ?: -1
                aheadAt = SystemClock.elapsedRealtime()
                if (p.size >= 5) {                                // v2.6+: T <ahead> <left> <right> <floor>
                    leftCm = p.getOrNull(2)?.toIntOrNull() ?: -1
                    rightCm = p.getOrNull(3)?.toIntOrNull() ?: -1
                } else { leftCm = -1; rightCm = -1 }             // older firmware: "T <ahead> <floor>" - no side readings
                addHit(ahead, 0.0); addHit(leftCm, 45.0); addHit(rightCm, -45.0)
                return true
            }
            line.startsWith("SCAN") && scanWaiter != null -> { scanWaiter?.complete(line); return true }
            mode == "off" -> return false
            line.startsWith("STOP") -> {
                setCurrent(0, 0)
                lastCmd = ""                                      // the robot stopped: the next command must really be sent
                Regex("""obstacle (\d+)cm""").find(line)?.let { m ->
                    ahead = m.groupValues[1].toInt(); aheadAt = SystemClock.elapsedRealtime()
                }
                bump = when {
                    "edge" in line -> "edge"
                    "side L" in line -> "side L"
                    "side R" in line -> "side R"
                    else -> "obstacle"
                }
                return true
            }
            line.startsWith("DONE drive") -> { setCurrent(0, 0); return true }
            line.startsWith("ERR") || line.startsWith("OK Q") -> return true
        }
        return false
    }

    // ------------------------------------------------------------------ position + map

    private fun setCurrent(l: Int, r: Int) {
        integrate()
        val now = SystemClock.elapsedRealtime()
        if (curL != 0 || curR != 0) {
            history.addLast(Seg(curL, curR, now - curSince))
            while (history.size > 60) history.removeFirst()
        }
        curL = l; curR = r; curSince = now
    }

    private fun integrate() {
        val now = SystemClock.elapsedRealtime()
        val dt = (now - lastIntegrate) / 1000.0
        lastIntegrate = now
        if (usingGyro) {
            if (!yawSet) { yaw0 = heading.yaw - theta; yawSet = true }
            theta = heading.yaw - yaw0                         // real heading from the gyroscope
        }
        if (curL == 0 && curR == 0) return
        val v = (curL + curR) / 2.0 * cmPerSecPerPct
        if (!usingGyro) theta += Math.toRadians((curR - curL) / 2.0 * degPerSecPerPct) * dt
        x += v * dt * cos(theta)
        y += v * dt * sin(theta)
    }

    private fun addHit(d: Int, headDeg: Double) {
        if (d < 5 || d > 250) return
        val a = theta + Math.toRadians(headDeg)
        val r = d + 6.0                                   // sensor sits ~6 cm in front of the centre
        synchronized(hits) {
            if (hits.length() < 400) hits.put(JSONArray().put((x + r * cos(a)).toInt()).put((y + r * sin(a)).toInt()))
        }
    }

    private suspend fun odometryLoop() {
        while (scope.isActive) {
            integrate()
            val now = SystemClock.elapsedRealtime()
            if (now - lastMapSent > 1000 && (mode != "off" || hits.length() > 0)) {
                lastMapSent = now
                val o = JSONObject().put("x", x.toInt()).put("y", y.toInt())
                    .put("theta", Math.toDegrees(theta).toInt()).put("mode", mode).put("gyro", usingGyro)
                synchronized(hits) {
                    o.put("hits", JSONArray(hits.toString()))
                    while (hits.length() > 0) hits.remove(0)
                }
                onMap(o)
            }
            delay(100)
        }
    }

    // ------------------------------------------------------------------ eyes

    private fun ensureDetector(): Boolean {
        if (detector != null) return true
        return try {
            val opts = ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("efficientdet_lite0.tflite").build())
                .setRunningMode(RunningMode.IMAGE)
                .setMaxResults(4)
                .setScoreThreshold(0.35f)
                .setCategoryAllowlist(listOf("person"))
                .build()
            detector = ObjectDetector.createFromOptions(ctx, opts)
            true
        } catch (e: Throwable) {
            detectorError = e.message ?: e.javaClass.simpleName
            false
        }
    }

    private fun detect(full: Bitmap) {
        val det = detector ?: return
        val scale = 320f / max(full.width, full.height)
        val bmp = if (scale < 1f) Bitmap.createScaledBitmap(full, (full.width * scale).toInt(), (full.height * scale).toInt(), true) else full
        val res = try { det.detect(BitmapImageBuilder(bmp).build()) } catch (_: Throwable) { return }
        val w = bmp.width.toFloat()
        val h = bmp.height.toFloat()
        val prev = target
        val people = res.detections()
        peopleSeen = people.size
        val best = people.maxByOrNull { d ->
            val b = d.boundingBox()
            val area = (b.width() / w) * (b.height() / h)
            val cx = b.centerX() / w
            val stick = if (prev != null && SystemClock.elapsedRealtime() - prev.at < 1500) 1f - min(1f, abs(cx - prev.cx) * 2) else 0.5f
            area * (0.6f + 0.4f * stick) * d.categories()[0].score()
        } ?: return
        val b = best.boundingBox()
        var cx = b.centerX() / w
        if (flip) cx = 1f - cx
        target = Target(cx, b.height() / h, SystemClock.elapsedRealtime())
    }

    // ------------------------------------------------------------------ follow

    private suspend fun followLoop() {
        var lostSince = 0L
        var lostTold = false
        var nearTold = false
        var lastSide = 1
        var searchTurnUntil = 0L
        var searchPauseUntil = 0L
        onFace("excited")
        while (scope.isActive && mode == "follow") {
            val now = SystemClock.elapsedRealtime()
            val b = bump
            if (b != null) {
                bump = null
                when {
                    b == "edge" -> {
                        onEvent("edge", "stopped at an edge while following")
                        wheels(-45, -45); delay(400); wheels(0, 0); delay(600)
                    }
                    b.startsWith("side") -> {                                 // brushed something: nudge away
                        turnInPlace(if (b == "side L") 1 else -1, 55); delay(250)
                    }
                    (target?.h ?: 0f) < 0.6f -> {                             // something in the way, not the person
                        wheels(-50, -50); delay(300)
                        val side = if ((target?.cx ?: 0.5f) >= 0.5f) 1 else -1
                        turnInPlace(side, 60); delay(350)
                        wheels(0, 0); delay(150)                              // no blind lunge forward: the loop re-checks first
                    }
                }
            }
            val t = target?.takeIf { now - it.at < 700 }
            if (t != null) {
                if (lostTold) { onEvent("found", "person in view again"); onFace("happy") }
                lostSince = 0; lostTold = false
                val err = t.cx - 0.5f
                lastSide = if (err >= 0) 1 else -1
                val close = t.h > 0.82f || (ahead in 2..45)
                if (close) {
                    if (!nearTold) { onEvent("near", "person is close - waiting"); onFace("love"); nearTold = true }
                    if (abs(err) > 0.18f) turnInPlace(lastSide, 40) else wheels(0, 0)
                } else {
                    if (nearTold && t.h < 0.7f) nearTold = false
                    if (abs(err) > 0.28f) {
                        turnInPlace(lastSide, 60)
                    } else {
                        var fwd = when {
                            t.h < 0.35f -> speed + 10
                            t.h < 0.6f -> speed
                            else -> speed - 10
                        }.coerceAtMost(MAX_FWD)
                        if (ahead in 2..80 || !aheadFresh(now)) fwd = min(fwd, speed - 15)   // something ahead, or no fresh reading
                        val turn = (err * 90).toInt() + sideAvoid()
                        wheels(fwd + turn, fwd - turn)
                    }
                }
            } else {
                if (lostSince == 0L) lostSince = now
                val lostFor = now - lostSince
                if (lostFor > 1500 && !lostTold) { onEvent("lost", "can't see anyone - searching"); onFace("curious"); lostTold = true }
                if (lostFor < 700) {
                    wheels(0, 0)
                } else if (now < searchTurnUntil) {
                    turnInPlace(lastSide, 45)
                } else if (now < searchPauseUntil) {
                    wheels(0, 0)
                } else {
                    val slow = lostFor > 20_000
                    searchTurnUntil = now + if (slow) 350 else 500
                    searchPauseUntil = searchTurnUntil + if (slow) 1500 else 600
                }
            }
            delay(130)
        }
    }

    /** Steering correction from the side readings: push away from whichever side is close (+ = right). */
    private fun sideAvoid(): Int {
        var t = 0
        if (leftCm in 2..45) t += (45 - leftCm) / 2
        if (rightCm in 2..45) t -= (45 - rightCm) / 2
        return t.coerceIn(-25, 25)
    }

    // ------------------------------------------------------------------ roam

    private suspend fun roamLoop() {
        var nextPause = SystemClock.elapsedRealtime() + Random.nextLong(25_000, 45_000)
        var lastPersonTold = 0L
        val blocks = ArrayDeque<Long>()
        onFace("curious")
        while (scope.isActive && mode == "roam") {
            val now = SystemClock.elapsedRealtime()
            val b = bump
            bump = null

            if (b != null && b.startsWith("side")) {          // brushed a side: steer away, keep going
                turnInPlace(if (b == "side L") 1 else -1, 55); delay(300)
                continue
            }
            val blocked = b != null || (aheadFresh(now) && ahead in 2..stopCm(speed))
            if (blocked) {
                blocks.addLast(now)
                while (blocks.isNotEmpty() && now - blocks.first() > 15_000) blocks.removeFirst()
                if (b == "edge") onEvent("edge", "found an edge while roaming - turned away")
                wheels(-50, -50); delay(if (b == "edge") 600 else 300); wheels(0, 0)
                if (blocks.size >= 4) {
                    onEvent("stuck", "kept getting blocked - backing out the way I came")
                    backtrack(3000)
                    blocks.clear()
                }
                chooseWayAndTurn()
                ahead = -1
                continue
            }
            if (now > nextPause) {
                wheels(0, 0)
                onEvent("pause", "stopped for a look around")
                delay(2500)
                nextPause = SystemClock.elapsedRealtime() + Random.nextLong(25_000, 45_000)
                continue
            }
            val t = target
            if (t != null && now - t.at < 1000 && t.h > 0.5f && now - lastPersonTold > 30_000) {
                lastPersonTold = now
                onEvent("person", "someone is nearby")
            }
            hint?.let { h ->                                   // Claude asked for a direction: take it now
                if (h == "left" || h == "right" || h == "back") { hint = null; turnBy(if (h == "left") 60.0 else if (h == "right") -60.0 else 180.0) }
                else hint = null
            }
            // slow down when something is ahead or the last reading is old (the head was looking sideways / BT lag)
            val fwd = if (ahead in 2..80 || !aheadFresh(now)) speed - 20 else speed.coerceAtMost(MAX_FWD)
            val turn = sideAvoid()
            wheels(fwd + turn, fwd - turn)
            delay(130)
        }
    }

    /** Stop, look in 5 directions, turn toward the most open one. */
    private suspend fun chooseWayAndTurn() {
        val scan = scan()
        // "SCAN 150:d 120:d 90:d 60:d 30:d"  (150 = left)
        val dirs = scan?.split(" ")?.drop(1)?.mapNotNull {
            val p = it.split(":")
            val a = p.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
            val d = p.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
            // -1 = no echo. That can mean "wide open", but just as often a wall seen at an angle or a soft sofa
            // that swallowed the sound. Treat it as "probably open-ish": it loses to a real long reading.
            (a - 90) to (if (d < 0) UNKNOWN_CM else d)
        } ?: emptyList()
        dirs.forEach { (a, d) -> if (d != UNKNOWN_CM) addHit(d, a.toDouble()) }
        val open = dirs.filter { it.second > 45 }
        val pick = if (open.isNotEmpty()) open.maxBy { it.second + Random.nextInt(0, 25) } else null
        when {
            pick == null -> turnBy(if (Random.nextBoolean()) 150.0 else -150.0)   // boxed in: turn around
            pick.first != 0 -> turnBy(pick.first * 1.1)
        }
    }

    private suspend fun scan(): String? {
        val w = CompletableDeferred<String>()
        scanWaiter = w
        setCurrent(0, 0)
        drive("C")
        val r = withTimeoutOrNull(3500) { w.await() }
        scanWaiter = null
        lastCmd = ""
        return r
    }

    /** Turn in place by this many degrees (positive = left / counter-clockwise).
     *  With the gyroscope it turns until the heading really changed by that much; otherwise by timing. */
    private suspend fun turnBy(deg: Double) {
        val dirFor = { d: Double -> if (d > 0) -1 else 1 }   // turnInPlace(+1) spins right
        if (usingGyro) {
            val target = theta + Math.toRadians(deg)
            val until = SystemClock.elapsedRealtime() + 4000
            while (SystemClock.elapsedRealtime() < until && mode != "off") {
                integrate()
                val left = Math.toDegrees(target - theta)
                if (abs(left) < 6) break
                turnInPlace(dirFor(left), if (abs(left) < 25) 42 else 58)   // slow down near the target
                delay(40)
            }
        } else {
            val pct = 55
            val ms = (abs(deg) / (pct * degPerSecPerPct) * 1000).toLong().coerceIn(80, 3000)
            val until = SystemClock.elapsedRealtime() + ms
            while (SystemClock.elapsedRealtime() < until && mode != "off") { turnInPlace(dirFor(deg), pct); delay(60) }
        }
        wheels(0, 0); delay(120)
    }

    /** Replay the last few seconds of driving backwards, to get out of a dead end. */
    private suspend fun backtrack(maxMs: Long) {
        setCurrent(0, 0)
        val segs = mutableListOf<Seg>()
        var total = 0L
        for (s in history.reversed()) {
            if (total >= maxMs) break
            segs += s; total += s.ms
        }
        history.clear()
        for (s in segs) {
            if (mode != "roam") return
            val until = SystemClock.elapsedRealtime() + min(s.ms, 1500)
            while (SystemClock.elapsedRealtime() < until && bump == null) { wheels(-s.l, -s.r); delay(100) }
            if (bump != null) { bump = null; break }        // backed into something: stop replaying
        }
        wheels(0, 0)
    }

    // ------------------------------------------------------------------ wheels

    private fun turnInPlace(dir: Int, pct: Int) = wheels(dir * pct, -dir * pct)

    /** The last distance reading is recent enough to trust. */
    private fun aheadFresh(now: Long) = now - aheadAt < 500

    /** Stop distance grows with speed: the reading is ~0.3-0.5 s old by the time we act on it. */
    private fun stopCm(pct: Int) = 25 + pct / 3                  // 65% -> 46 cm, 45% -> 40 cm

    private var lastCmd = ""
    private var lastCmdAt = 0L

    /** Send wheel speeds; tiny values are bumped up so the motors actually turn.
     *  Unchanged commands are only repeated every 300 ms (keep-alive), to keep the serial line quiet. */
    private fun wheels(l: Int, r: Int) {
        fun fix(v: Int): Int {
            val c = (v.coerceIn(-100, 100) / 3) * 3
            return if (c != 0 && abs(c) < 35) 35 * (if (c > 0) 1 else -1) else c
        }
        val fl = fix(l)
        val fr = fix(r)
        val body = "W$fl,$fr"
        val cmd = "$body*${checksum(body)}"                      // firmware v2.7 drops garbled commands
        val now = SystemClock.elapsedRealtime()
        if (cmd == lastCmd && now - lastCmdAt < 300) return
        if (fl != curL || fr != curR) setCurrent(fl, fr)
        lastCmd = cmd
        lastCmdAt = now
        drive(cmd)
    }

    private fun checksum(s: String): Int { var x = 0; for (c in s) x = x xor c.code; return x and 0xFF }

    fun status(): String = "$mode${if (mode != "off") " people=$peopleSeen ahead=$ahead L=$leftCm R=$rightCm" else ""}"

    fun shutdown() {
        stop(silent = true)
        odoJob?.cancel()
        try { detector?.close() } catch (_: Throwable) {}
    }
}
