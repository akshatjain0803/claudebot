package com.akshat.claudebot

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * The robot's "spinal cord": fast movement modes that run on the phone, in parallel with Claude.
 *
 *  follow - sees people with an on-device detector (MediaPipe, ~8 fps) and drives after the nearest one,
 *           continuously. Stops and waits when the person is close, carries on when they walk away,
 *           searches by turning when they're lost. Runs until told to stop.
 *  roam   - wanders the house continuously: cruise, back off from obstacles / edges, turn, carry on.
 *
 * Claude is told about the important moments (started, near, lost, found, stuck...) and keeps talking
 * while the wheels keep going - it never has to wait for Claude.
 */
class Autopilot(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val camera: CameraSnap,
    private val drive: (String) -> Boolean,                  // send a firmware command over Bluetooth
    private val onEvent: (state: String, detail: String) -> Unit,
    private val onFace: (String) -> Unit,
) {
    @Volatile var mode = "off"
        private set

    // settings (persisted by BodyController)
    var flip = false          // swap left/right if the robot turns the wrong way
    var speed = 65            // cruise wheel speed %

    // ---- what the eyes see
    private data class Target(val cx: Float, val h: Float, val area: Float, val at: Long)
    @Volatile private var target: Target? = null
    @Volatile var peopleSeen = 0
        private set
    private var detector: ObjectDetector? = null
    private var detectorError: String? = null

    // ---- what the body feels (telemetry from firmware v2.3: "T <dist> <floorL><floorR>")
    @Volatile private var dist = -1
    @Volatile private var lastTeleAt = 0L
    @Volatile private var bump: String? = null           // "edge" / "obstacle" from a STOP line

    private var job: Job? = null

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
        camera.addConsumer("autopilot", if (newMode == "follow") 8 else 3) { bmp -> detect(bmp) }
        job = scope.launch { if (newMode == "follow") followLoop() else roamLoop() }
        onEvent("started", newMode)
    }

    fun stop(silent: Boolean = false) {
        val was = mode
        job?.cancel()
        job = null
        camera.removeConsumer("autopilot")
        if (was != "off") {
            drive("W0,0"); lastCmd = ""
            mode = "off"
            if (!silent) onEvent("stopped", was)
        }
    }

    /** Lines from the robot. Returns true if the autopilot consumed it (don't bother Claude). */
    fun onRobotLine(line: String): Boolean {
        when {
            line.startsWith("T ") -> {
                val p = line.split(" ")
                dist = p.getOrNull(1)?.toIntOrNull() ?: -1
                lastTeleAt = SystemClock.elapsedRealtime()
                return true
            }
            mode == "off" -> return false
            line.startsWith("STOP edge") -> { bump = "edge"; return true }
            line.startsWith("STOP obstacle") -> { bump = "obstacle"; return true }
            line.startsWith("DONE drive") || line.startsWith("ERR") -> return true
        }
        return false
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
        // pick the biggest person, preferring whoever we were already following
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
        target = Target(cx, b.height() / h, (b.width() / w) * (b.height() / h), SystemClock.elapsedRealtime())
    }

    // ------------------------------------------------------------------ follow

    private suspend fun followLoop() {
        var lostSince = 0L
        var lostTold = false
        var nearTold = false
        var lastSide = 1                       // +1 = person was last on the right
        var searchTurnUntil = 0L
        var searchPauseUntil = 0L
        onFace("excited")
        while (scope.isActive && mode == "follow") {
            val now = SystemClock.elapsedRealtime()
            bump?.let { b ->
                bump = null
                if (b == "edge") {
                    onEvent("edge", "stopped at an edge while following")
                    send("W-45,-45"); delay(400); send("W0,0"); delay(600)
                } else if (b == "obstacle" && (target?.h ?: 0f) < 0.6f) {
                    // something is in the way and it isn't the person: back off and swing around it
                    send("W-50,-50"); delay(300)
                    val side = if ((target?.cx ?: 0.5f) >= 0.5f) 1 else -1
                    turnInPlace(side, 60); delay(350)
                    wheels(speed, speed); delay(250)
                }
            }
            val t = target?.takeIf { now - it.at < 700 }
            if (t != null) {
                if (lostTold) { onEvent("found", "person in view again"); onFace("happy") }
                lostSince = 0; lostTold = false
                val err = t.cx - 0.5f
                lastSide = if (err >= 0) 1 else -1
                val close = t.h > 0.82f || (dist in 2..45)
                if (close) {
                    if (!nearTold) { onEvent("near", "person is close - waiting"); onFace("love"); nearTold = true }
                    // stay facing them
                    if (abs(err) > 0.18f) turnInPlace(lastSide, 40) else send("W0,0")
                } else {
                    if (nearTold && t.h < 0.7f) nearTold = false
                    if (abs(err) > 0.28f) {
                        turnInPlace(lastSide, 60)
                    } else {
                        // farther away -> faster; steer proportionally
                        val fwd = when {
                            t.h < 0.35f -> speed + 20          // far: hurry
                            t.h < 0.6f -> speed + 5
                            else -> speed - 10
                        }
                        val turn = (err * 90).toInt()
                        wheels(fwd + turn, fwd - turn)
                    }
                }
            } else {
                if (lostSince == 0L) lostSince = now
                val lostFor = now - lostSince
                if (lostFor > 1500 && !lostTold) { onEvent("lost", "can't see anyone - searching"); onFace("curious"); lostTold = true }
                if (lostFor < 700) {
                    send("W0,0")                                  // brief pause: maybe just a missed frame
                } else if (now < searchTurnUntil) {
                    turnInPlace(lastSide, 45)
                } else if (now < searchPauseUntil) {
                    send("W0,0")                                  // hold still so the camera gets a sharp look
                } else {
                    val slow = lostFor > 20_000
                    searchTurnUntil = now + if (slow) 350 else 500
                    searchPauseUntil = searchTurnUntil + if (slow) 1500 else 600
                }
            }
            delay(130)
        }
    }

    // ------------------------------------------------------------------ roam

    private suspend fun roamLoop() {
        var nextPause = SystemClock.elapsedRealtime() + Random.nextLong(25_000, 45_000)
        var curve = 0
        var lastPersonTold = 0L
        onFace("curious")
        while (scope.isActive && mode == "roam") {
            val now = SystemClock.elapsedRealtime()
            val b = bump.also { bump = null }
            val blocked = b != null || (dist in 2..40)
            if (blocked) {
                if (b == "edge") onEvent("edge", "found an edge while roaming - turned away")
                send("W-50,-50"); delay(if (b == "edge") 600 else 350)
                val dir = if (Random.nextBoolean()) 1 else -1
                val turnMs = Random.nextLong(450, 1100)
                val until = SystemClock.elapsedRealtime() + turnMs
                while (SystemClock.elapsedRealtime() < until && mode == "roam") { turnInPlace(dir, 55); delay(120) }
                send("W0,0"); delay(150)
                dist = -1
                continue
            }
            if (now > nextPause) {
                send("W0,0")
                onEvent("pause", "stopped for a look around")
                delay(2500)
                nextPause = SystemClock.elapsedRealtime() + Random.nextLong(25_000, 45_000)
                continue
            }
            target?.let { t ->
                if (now - t.at < 1000 && t.h > 0.5f && now - lastPersonTold > 30_000) {
                    lastPersonTold = now
                    onEvent("person", "someone is nearby")
                }
            }
            if (Random.nextInt(25) == 0) curve = Random.nextInt(-12, 13)
            wheels(speed + curve, speed - curve)
            delay(130)
        }
    }

    // ------------------------------------------------------------------ wheels

    private fun turnInPlace(dir: Int, pct: Int) = wheels(dir * pct, -dir * pct)

    private var lastCmd = ""
    private var lastCmdAt = 0L

    /** Send wheel speeds; tiny values are bumped up so the motors actually turn.
     *  Unchanged commands are only repeated every 300 ms (keep-alive), to keep the serial line quiet. */
    private fun wheels(l: Int, r: Int) {
        fun fix(v: Int): Int {
            val c = (v.coerceIn(-100, 100) / 3) * 3          // coarse steps -> fewer "changes"
            return if (c != 0 && abs(c) < 35) 35 * (if (c > 0) 1 else -1) else c
        }
        send("W${fix(l)},${fix(r)}")
    }

    private fun send(cmd: String) {
        val now = SystemClock.elapsedRealtime()
        if (cmd == lastCmd && now - lastCmdAt < 300) return
        lastCmd = cmd
        lastCmdAt = now
        drive(cmd)
    }

    fun status(): String = "$mode${if (mode != "off") " people=$peopleSeen dist=$dist" else ""}"

    fun shutdown() {
        stop(silent = true)
        try { detector?.close() } catch (_: Throwable) {}
    }
}
