package com.akshat.claudebot

import android.content.Context
import androidx.activity.ComponentActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Glue between the face, voice, camera, robot (Bluetooth) and brain (Wi-Fi).
 * Also runs the fast "instinct" layer: instant reactions, petting, getting sleepy.
 */
class BodyController(private val activity: ComponentActivity) {

    data class UiState(
        val emotion: String = "happy",
        val speaking: Boolean = false,
        val listening: Boolean = false,
        val wifi: Boolean = false,
        val bt: Boolean = false,
        val caption: String = "",
        val hearing: String = "",
        val waiting: Boolean = false,
        val lastReplyMs: Long = 0,
        val micOn: Boolean = true,
        val mode: String = "off",
    )

    val state = MutableStateFlow(UiState())
    val update = MutableStateFlow<Updater.Info?>(null)

    private val prefs = activity.getSharedPreferences("claudebot", Context.MODE_PRIVATE)
    var serverUrl: String
        get() = prefs.getString("server", "ws://192.168.1.10:8765") ?: ""
        set(v) = prefs.edit().putString("server", v.trim()).apply()
    var micOn: Boolean
        get() = prefs.getBoolean("mic", true)
        set(v) = prefs.edit().putBoolean("mic", v).apply()
    var robotName: String
        get() = prefs.getString("robot", "HC-05") ?: "HC-05"
        set(v) = prefs.edit().putString("robot", v.trim()).apply()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var voice: Voice
    private lateinit var bt: BtLink
    private lateinit var brain: BrainLink
    private lateinit var camera: CameraSnap
    private lateinit var discovery: Discovery
    private lateinit var autopilot: Autopilot
    private lateinit var heading: Heading
    private lateinit var eyes: ArEyes
    /** "ar" = rear camera + ARCore depth/position (no face camera), "front" = the old selfie camera. */
    private var eyesMode: String
        get() = prefs.getString("eyes", "ar") ?: "ar"
        set(v) = prefs.edit().putString("eyes", v).apply()
    private var lastTeleSent = 0L

    // tickle: taps within a short window
    private val taps = ArrayDeque<Long>()

    // latency tracking: heard -> first reply from the brain
    private var heardAt = 0L
    private var waitJob: Job? = null

    private var started = false
    private var lastEventAt = System.currentTimeMillis()
    private var baseEmotion = "happy"
    private var tempJob: Job? = null

    fun start() {
        if (started) return
        started = true

        voice = Voice(
            activity,
            onHeard = { text, lang, earMs, loud -> onHeard(text, lang, earMs, loud) },
            onPartial = { p -> state.update { it.copy(hearing = p) } },
            onUserStoppedTalking = { onUserStoppedTalking() },
            onSpokenDone = {
                state.update { it.copy(speaking = false) }
                send(JSONObject().put("type", "spoken"))
            },
            onListeningChanged = { l -> state.update { it.copy(listening = l) } },
        )
        bt = BtLink(
            activity,
            deviceName = { robotName },
            onLine = { line -> activity.runOnUiThread { onRobotLine(line) } },
            onConnected = { c ->
                state.update { it.copy(bt = c) }
                btSince = if (c) System.currentTimeMillis() else 0L
                sendStatus()
                if (c) scope.launch { kotlinx.coroutines.delay(1500); bt.send("?") }   // ask the robot how its IR sensors are set
            },
        )
        brain = BrainLink(
            url = { serverUrl },
            onMessage = { msg -> scope.launch { onBrainMessage(msg) } },
            onConnected = { c ->
                state.update { it.copy(wifi = c) }
                if (c) {
                    send(JSONObject().put("type", "hello").put("version", BuildConfig.VERSION_CODE))
                    sendStatus()
                }
            },
        )
        camera = CameraSnap(activity)
        eyes = ArEyes(activity, camera) { st -> activity.runOnUiThread { onEyesState(st) } }
        discovery = Discovery(activity) { url -> onBrainFound(url) }
        heading = Heading(activity).also { it.start() }
        autopilot = Autopilot(
            activity, scope, camera,
            drive = { cmd -> bt.send(cmd) },
            onEvent = { st, detail -> onAutopilotEvent(st, detail) },
            onFace = { e -> if (!state.value.speaking) setEmotion(e) },
            onMap = { o -> send(o.put("type", "map")) },
            heading = heading,
            onSetting = { k, v -> prefs.edit().putFloat(if (k == "cm_per_pct") "cm_per_pct" else k, v).apply() },
            onMirrorLearned = { m ->
                prefs.edit().putBoolean("follow_flip", m).apply()
                send(JSONObject().put("type", "robot").put("line", "INFO camera left/right learned: " + (if (m) "mirrored" else "normal")))
                sendStatus()
            },
        ).apply {
            flip = prefs.getBoolean("follow_flip", false)
            cmPerSecPerPct = prefs.getFloat("cm_per_pct", 0.5f)
            degPerSecPerPct = prefs.getFloat("deg_per_pct", 2.1f)
            trim = prefs.getFloat("trim", 0f)
            bumperMode = prefs.getBoolean("bumpers", false)
            if (prefs.contains("home_x")) {
                homeX = prefs.getFloat("home_x", 0f).toDouble(); homeY = prefs.getFloat("home_y", 0f).toDouble(); homeSet = true
            }
            speed = prefs.getInt("follow_speed", 65)
        }

        voice.listenEnabled = micOn
        state.update { it.copy(micOn = micOn) }
        voice.init()
        bt.start()
        brain.start()
        startEyes()
        discovery.start()

        scope.launch { instinctLoop() }
        scope.launch {
            while (true) {
                checkUpdate()
                delay(6 * 60 * 60 * 1000L)
            }
        }
    }

    // ---------------- eyes: AR rear camera (depth + position) or the old front camera ----------------

    private fun startEyes() {
        autopilot.eyes = null
        if (eyesMode == "ar") {
            camera.unbind()
            camera.external = { eyes.snapshot() }
            camera.liveOverlay = { b -> eyes.overlay(b) }
            autopilot.flip = false                          // rear camera: not a mirror image
            if (eyes.start()) autopilot.eyes = eyes
            else if (eyes.state == "unsupported" || eyes.state.startsWith("error")) useFrontCamera()
            else if (eyes.state == "checking") scope.launch { delay(2000); if (eyesMode == "ar" && !eyes.running) startEyes() }
        } else useFrontCamera()
    }

    private fun useFrontCamera() {
        eyes.stop()
        autopilot.eyes = null
        camera.liveOverlay = null
        camera.bind()
    }

    private var eyesToldAt = 0L
    private var arRetries = 0
    private fun onEyesState(st: String) {
        if (st == "unsupported") {
            send(JSONObject().put("type", "robot").put("line", "INFO AR eyes: not supported on this phone - using the front camera"))
            if (eyesMode == "ar") useFrontCamera()
        } else if (st.startsWith("error")) {
            // camera taken away for a moment (screen off, another app...): try again a few times before giving up
            arRetries++
            send(JSONObject().put("type", "robot").put("line", "INFO AR eyes stopped ($st) - retry $arRetries/5"))
            if (eyesMode == "ar") {
                if (arRetries <= 5) scope.launch { delay(3000L * arRetries); if (eyesMode == "ar" && !eyes.running) startEyes() }
                else useFrontCamera()
            }
        } else if (st == "tracking" && System.currentTimeMillis() - eyesToldAt > 60_000) {
            arRetries = 0
            eyesToldAt = System.currentTimeMillis()
            send(JSONObject().put("type", "robot").put("line", "INFO AR eyes tracking (depth ${if (eyes.depthSupported) "on" else "not supported"})"))
        }
        sendStatus()
    }

    /** Back from the Play Store "install Google Play Services for AR" screen. */
    fun onResume() {
        if (!started) return
        if (eyesMode == "ar" && !eyes.running) { arRetries = 0; startEyes() }   // back in front: AR eyes on again
    }

    fun setEyes(m: String) {
        val want = if (m == "front") "front" else "ar"
        eyesMode = want
        if (want == "ar") startEyes() else useFrontCamera()
        sendStatus()
    }

    // ---------------- messages from the brain (laptop / Claude) ----------------

    private fun onBrainMessage(m: JSONObject) {
        lastEventAt = System.currentTimeMillis()
        when (m.optString("type")) {
            "say" -> {
                replyArrived()
                m.optString("emotion").takeIf { it.isNotBlank() }?.let { setEmotion(it) }
                val text = m.optString("text")
                state.update { it.copy(speaking = true, caption = text) }
                voice.speak(text, m.optString("lang").ifBlank { null })
            }
            "face" -> { replyArrived(); setEmotion(m.optString("emotion", "neutral")) }
            "robot" -> {
                val cmd = m.optString("cmd")
                // dashboard hold-to-drive: goes through the autopilot for wheel trim, gyro straight-line hold and mapping
                if (m.optString("id") == "hold" && cmd.startsWith("W")) {
                    if (autopilot.mode != "off") autopilot.stop()
                    val p = cmd.substringBefore('*').drop(1).split(",")
                    val l = p.getOrNull(0)?.toIntOrNull() ?: 0
                    val r = p.getOrNull(1)?.toIntOrNull() ?: 0
                    if (l == 0 && r == 0) bt.send("W0,0") else autopilot.manualDrive(l, r)
                    return
                }
                // Claude driving by hand takes over from follow / roam
                if (autopilot.mode != "off" && cmd.isNotEmpty() && cmd[0].uppercaseChar() in "FBLRWS") autopilot.stop()
                if (!bt.send(cmd)) {
                    send(JSONObject().put("type", "robot").put("line", "ERR phone is not connected to the robot (Bluetooth)"))
                }
            }
            "photo" -> {
                val id = m.optString("id")
                camera.take { b64, err ->
                    val o = JSONObject().put("type", "photo").put("id", id)
                    if (b64 != null) o.put("jpeg", b64) else o.put("error", err)
                    send(o)
                }
            }
            "live" -> {
                if (m.optBoolean("enabled", false)) {
                    camera.startLive(m.optInt("fps", 4)) { b64 ->
                        send(JSONObject().put("type", "frame").put("jpeg", b64))
                    }
                } else camera.stopLive()
            }
            "listen" -> {
                // The mic button on the face wins: if the user muted the robot, Claude can only change the language.
                val want = m.optBoolean("enabled", true) && micOn
                voice.setListening(want, m.optString("lang").ifBlank { null })
            }
            "mic" -> setMic(m.optBoolean("enabled", true))
            "mode" -> setMode(m.optString("mode", "off"))
            "roam_hint" -> autopilot.hint = m.optString("direction").ifBlank { null }
            "map_reset" -> autopilot.resetMap()
            "ear_gate" -> { earGate = m.optDouble("db", 3.0).toFloat(); sendStatus() }
            "map_pose" -> {
                autopilot.restorePose(m.optDouble("x"), m.optDouble("y"), m.optDouble("theta"))
                if (m.has("hx")) {
                    autopilot.homeX = m.optDouble("hx"); autopilot.homeY = m.optDouble("hy"); autopilot.homeSet = true
                }
            }
            "set_home" -> {
                autopilot.setHome()
                prefs.edit().putFloat("home_x", autopilot.homeX.toFloat()).putFloat("home_y", autopilot.homeY.toFloat()).apply()
                send(JSONObject().put("type", "home_set").put("x", autopilot.homeX).put("y", autopilot.homeY))
            }
            "follow_settings" -> {
                if (m.has("flip")) { autopilot.flip = m.optBoolean("flip"); prefs.edit().putBoolean("follow_flip", autopilot.flip).apply() }
                if (m.has("cm_per_pct")) { autopilot.cmPerSecPerPct = m.optDouble("cm_per_pct").toFloat(); prefs.edit().putFloat("cm_per_pct", autopilot.cmPerSecPerPct).apply() }
                if (m.has("deg_per_pct")) { autopilot.degPerSecPerPct = m.optDouble("deg_per_pct").toFloat(); prefs.edit().putFloat("deg_per_pct", autopilot.degPerSecPerPct).apply() }
                if (m.has("speed")) { autopilot.speed = m.optInt("speed", 65).coerceIn(35, 85); prefs.edit().putInt("follow_speed", autopilot.speed).apply() }
                sendStatus()
            }
            "voice" -> {
                voice.pitch = m.optDouble("pitch", voice.pitch.toDouble()).toFloat()
                voice.rate = m.optDouble("rate", voice.rate.toDouble()).toFloat()
            }
            "stop_speaking" -> {
                voice.stopSpeaking()
                state.update { it.copy(speaking = false) }
            }
            "chirp" -> voice.chirp(m.optString("kind", "ack"))
            "ping" -> send(JSONObject().put("type", "pong"))
            "eyes" -> setEyes(m.optString("mode", "ar"))
            "status" -> sendStatus()
        }
    }

    // ---------------- instincts (instant, no Claude needed) ----------------

    /** How loud (above room noise, dB) speech must be to count as talking to the robot. Set from the dashboard. */
    var earGate: Float
        get() = prefs.getFloat("ear_gate", 3f)
        set(v) = prefs.edit().putFloat("ear_gate", v).apply()

    private fun onHeard(text: String, lang: String, earMs: Long, loudDb: Float) {
        lastEventAt = System.currentTimeMillis()
        val quickStop = listOf("stop", "ruko", "रुको", "bas").any { it in text.lowercase() }
        if (loudDb < earGate && !quickStop) {
            // too quiet = probably other people talking in the room, not to me. Tell the dashboard, not Claude.
            state.update { it.copy(hearing = "") }
            send(JSONObject().put("type", "ignored").put("text", text).put("loud_db", loudDb.toDouble()))
            return
        }
        state.update { it.copy(hearing = text) }
        quickCommand(text)
        if (brain.connected) {
            heardAt = System.currentTimeMillis()
            send(JSONObject().put("type", "heard").put("text", text).put("lang", lang)
                .put("ear_ms", earMs).put("engine", voice.engine).put("loud_db", "%.1f".format(loudDb)))
            waitForReply()
        } else {
            setEmotion("confused")
            voice.speak("Hmm, I can't reach my brain right now.", "en-IN")
        }
    }

    /** Keep a "thinking" face while Claude is working, with a small "hmm" if it takes long. */
    private fun waitForReply() {
        waitJob?.cancel()
        tempJob?.cancel()
        state.update { it.copy(emotion = "thinking", waiting = true) }
        waitJob = scope.launch {
            delay(1800)
            if (state.value.waiting) voice.chirp("hmm")
            delay(8000)
            if (state.value.waiting) {
                state.update { it.copy(waiting = false, emotion = baseEmotion) }
            }
        }
    }

    private fun replyArrived() {
        if (!state.value.waiting) return
        waitJob?.cancel()
        val ms = if (heardAt > 0) System.currentTimeMillis() - heardAt else 0
        state.update { it.copy(waiting = false, emotion = baseEmotion, lastReplyMs = ms, hearing = "") }
        send(JSONObject().put("type", "latency").put("reply_ms", ms))
    }

    private fun onUserStoppedTalking() {
        // Instant reaction while Claude thinks: perk up + little chirp.
        lastEventAt = System.currentTimeMillis()
        if (baseEmotion == "sleepy") baseEmotion = "happy"
        tempJob?.cancel()
        state.update { it.copy(emotion = "thinking") }
        voice.chirp("ack")
    }

    private fun onBrainFound(url: String) {
        // Adopt the broadcast address if we're not connected (new Wi-Fi / hotspot / laptop IP changed).
        activity.runOnUiThread {
            if (!brain.connected && url != serverUrl) {
                serverUrl = url
                brain.reconnectNow()
            }
        }
    }

    /** Mic button on the face (and dashboard): stop / start listening. */
    fun setMic(on: Boolean) {
        micOn = on
        state.update { it.copy(micOn = on, hearing = "") }
        if (::voice.isInitialized) voice.setListening(on)
        if (::voice.isInitialized) voice.chirp(if (on) "happy" else "beep")
        send(JSONObject().put("type", "mic").put("enabled", on))
        sendStatus()
    }

    fun toggleMic() = setMic(!micOn)

    // ---------------- movement modes (run on the phone, in parallel with Claude) ----------------

    fun setMode(m: String) {
        if (m == "off") autopilot.stop() else autopilot.start(m)
        state.update { it.copy(mode = autopilot.mode) }
        sendStatus()
    }

    private fun onAutopilotEvent(st: String, detail: String) {
        state.update { it.copy(mode = autopilot.mode) }
        lastEventAt = System.currentTimeMillis()
        send(JSONObject().put("type", "mode_event").put("mode", autopilot.mode).put("state", st).put("detail", detail))
        sendStatus()
    }

    /** Instant reflexes for a few phrases, before Claude even hears them. Claude still gets the words. */
    private fun quickCommand(text: String) {
        val t = " " + text.lowercase() + " "
        val stopWords = listOf(" stop", "ruko", "ruk ja", "ruk jao", "रुको", "रुक जा", "बस ", " bas ", "stay")
        val followWords = listOf("follow me", "follow kar", "mere peeche", "mere piche", "peeche aao", "piche aao", "मेरे पीछे", "पीछे आओ", "start following")
        val roamWords = listOf("roam", "go explore", "explore", "ghoomo", "ghum lo", "घूमो", "घूम")
        val homeWords = listOf("go home", "go to home", "ghar jao", "ghar chalo", "home jao", "घर जाओ", "घर चलो")
        val comeWords = listOf("come here", "idhar aao", "idhar aa", "paas aao", "इधर आओ", "पास आओ")
        when {
            stopWords.any { it in t } && autopilot.mode != "off" -> { setMode("off"); voice.chirp("ack") }
            homeWords.any { it in t } -> { setMode("home"); voice.chirp("happy") }
            followWords.any { it in t } || comeWords.any { it in t } -> { setMode("follow"); voice.chirp("happy") }
            roamWords.any { it in t } && autopilot.mode != "roam" -> { setMode("roam"); voice.chirp("happy") }
        }
    }

    private var btSince = 0L

    private fun onRobotLine(line: String) {
        // remember which way the IR sensors are mounted (dashboard: floor edges / corner bumpers)
        // the robot's own status says which way the IR sensors are set - trust it over the saved pref
        if (line.startsWith("STATUS") && ::autopilot.isInitialized && ("ir=bumper" in line || "ir=edge" in line)) {
            autopilot.bumperMode = "ir=bumper" in line; prefs.edit().putBoolean("bumpers", autopilot.bumperMode).apply()
        }
        if (line.startsWith("OK I") && ::autopilot.isInitialized) {
            autopilot.bumperMode = line.trim().endsWith("1"); prefs.edit().putBoolean("bumpers", autopilot.bumperMode).apply()
        }
        // The Arduino restarting on its own while connected = its power dipped (weak battery / power bank).
        if (line.startsWith("CLAUDEBOT v") && btSince > 0 && System.currentTimeMillis() - btSince > 5000) {
            send(JSONObject().put("type", "robot").put("line", "RESET power dipped - battery may be low"))
        }
        if (::autopilot.isInitialized && autopilot.onRobotLine(line)) {
            // telemetry for the dashboard, at most once a second
            val now = System.currentTimeMillis()
            if (line.startsWith("T ") && now - lastTeleSent > 1000) {
                lastTeleSent = now
                send(JSONObject().put("type", "telemetry").put("line", line))
            }
            return
        }
        send(JSONObject().put("type", "robot").put("line", line))
    }

    /** Petting: 1-2 taps = love, 3-4 = giggly wiggle, 5+ = "stop tickling me!" */
    fun onTouched() {
        lastEventAt = System.currentTimeMillis()
        val now = System.currentTimeMillis()
        taps.addLast(now)
        while (taps.isNotEmpty() && now - taps.first() > 3000) taps.removeFirst()
        val n = taps.size
        send(JSONObject().put("type", "touch").put("taps", n))
        when {
            n >= 5 -> {
                voice.chirp("angry")
                tempEmotion("angry", 3000)
                if (n == 5 && !state.value.speaking) voice.speak("Hey! Stop it! That tickles too much!", "en-IN")
            }
            n >= 3 -> {
                voice.chirp("happy")
                tempEmotion("excited", 2000)
                if (autopilot.mode == "off") scope.launch {        // giggle wiggle
                    repeat(2) {
                        bt.send("W55,-55"); delay(140)
                        bt.send("W-55,55"); delay(140)
                    }
                    bt.send("W0,0")
                }
            }
            else -> {
                voice.chirp("happy")
                tempEmotion("love", 2500)
            }
        }
    }

    private var statusTick = 0

    private suspend fun instinctLoop() {
        while (true) {
            delay(5000)
            statusTick++
            if (statusTick % 12 == 0 || (::eyes.isInitialized && eyes.running)) sendStatus()   // battery etc.; AR depth every 5 s
            val idle = System.currentTimeMillis() - lastEventAt
            val s = state.value
            if (idle > 120_000 && s.emotion != "sleepy" && !s.speaking) {
                setEmotion("sleepy")
                send(JSONObject().put("type", "idle").put("seconds", idle / 1000))
            }
        }
    }

    // ---------------- helpers ----------------

    fun setEmotion(e: String) {
        tempJob?.cancel()
        baseEmotion = e
        state.update { it.copy(emotion = e) }
    }

    private fun tempEmotion(e: String, ms: Long) {
        tempJob?.cancel()
        state.update { it.copy(emotion = e) }
        tempJob = scope.launch {
            delay(ms)
            state.update { it.copy(emotion = baseEmotion) }
        }
    }

    private fun send(o: JSONObject) {
        if (::brain.isInitialized) brain.send(o)
    }

    private fun phoneBattery(): Int {
        val bm = activity.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
        return bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }

    private fun sendStatus() {
        if (!::bt.isInitialized) return
        send(
            JSONObject().put("type", "status")
                .put("bt", bt.connected)
                .put("ears", if (::voice.isInitialized) voice.engine else "?")
                .put("live", if (::camera.isInitialized) camera.live else false)
                .put("mic", micOn)
                .put("phone_battery", phoneBattery())
                .put("ear_gate", earGate.toDouble())
                .put("trim", if (::autopilot.isInitialized) "%.2f".format(autopilot.trim) else "0")
                .put("gyro", if (::autopilot.isInitialized) autopilot.usingGyro else false)
                .put("mode", if (::autopilot.isInitialized) autopilot.status() else "off")
                .put("follow_flip", if (::autopilot.isInitialized) autopilot.flip else false)
                .put("version", BuildConfig.VERSION_CODE)
                .put("eyes", if (::eyes.isInitialized && ::autopilot.isInitialized && autopilot.eyes != null) "ar" else "front")
                .put("ar_state", if (::eyes.isInitialized) eyes.state else "off")
                .put("depth", if (::eyes.isInitialized && eyes.depthFresh) "${eyes.aheadCm}/${eyes.leftGapCm}/${eyes.rightGapCm}" else "")
                .put("cam_height", if (::eyes.isInitialized) eyes.camHeightCm else -1)
        )
    }

    fun saveSettings(server: String, robot: String) {
        serverUrl = server
        robotName = robot
        if (::brain.isInitialized) brain.reconnectNow()
    }

    fun testVoice() {
        if (::voice.isInitialized) {
            state.update { it.copy(speaking = true, caption = "Hi! I'm ClaudeBot!") }
            voice.speak("Hi! I'm ClaudeBot! Nice to meet you!", "en-IN")
        }
    }

    fun checkUpdateNow() {
        scope.launch { checkUpdate() }
    }

    private suspend fun checkUpdate() {
        val client = if (::brain.isInitialized) brain.client else return
        val info = withContext(Dispatchers.IO) {
            Updater.check(client, BuildConfig.UPDATE_REPO, BuildConfig.VERSION_CODE)
        }
        if (info != null) update.value = info
    }

    fun dismissUpdate() {
        update.value = null
    }

    fun shutdown() {
        if (!started) return
        autopilot.shutdown()
        eyes.stop()
        heading.stop()
        voice.shutdown()
        discovery.stop()
        bt.stop()
        brain.stop()
        scope.cancel()
    }
}
