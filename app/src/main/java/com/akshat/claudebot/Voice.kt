package com.akshat.claudebot

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Mouth + ears.
 *
 * Ears v2 (faster + more reliable):
 *  - prefers the phone's ON-DEVICE recognizer (no network round trip, no beeps) and falls back
 *    to the normal Google recognizer if the language isn't available offline;
 *  - "early finish": as soon as you stop talking we send what we already heard instead of waiting
 *    for the recognizer's slow final result (saves ~0.5-1.5 s);
 *  - a watchdog restarts the ears if they ever get stuck;
 *  - system beeps are muted so restarts are silent.
 */
class Voice(
    private val ctx: Context,
    private val onHeard: (text: String, lang: String, earMs: Long, loudDb: Float) -> Unit,
    private val onPartial: (text: String) -> Unit,
    private val onUserStoppedTalking: () -> Unit,
    private val onSpokenDone: () -> Unit,
    private val onListeningChanged: (Boolean) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var tone: ToneGenerator? = null

    // one listening session
    private var partial = ""
    private var delivered = false
    private var speechEndedAt = 0L
    private var lastCallbackAt = SystemClock.elapsedRealtime()
    private var busy = false
    private var peakRms = -100f
    @Volatile private var noiseRms = 0f
    private var inSpeech = false

    var useOnDevice = true          // switched off automatically if the offline model can't do the language
    var listenLang = "en-IN"
    var listenEnabled = true
    @Volatile var speaking = false
        private set
    val engine: String get() = if (onDeviceActive) "on-device" else "google"
    private var onDeviceActive = false

    var pitch = 1.6f
    var rate = 1.08f

    fun init() {
        tone = try { ToneGenerator(AudioManager.STREAM_MUSIC, 60) } catch (e: Exception) { null }
        muteBeeps(true)
        tts = TextToSpeech(ctx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true
                tts?.setPitch(pitch)
                tts?.setSpeechRate(rate)
                tts?.language = Locale("en", "IN")
            }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = finished()
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finished()
            private fun finished() {
                main.post {
                    if (tts?.isSpeaking == true) return@post
                    speaking = false
                    onSpokenDone()
                    startListeningSoon(250)
                }
            }
        })
        if (SpeechRecognizer.isRecognitionAvailable(ctx) || canOnDevice()) {
            createRecognizer()
            startListeningSoon(800)
            main.postDelayed(watchdog, 4000)
        }
    }

    private fun canOnDevice(): Boolean =
        Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)

    private fun createRecognizer() {
        try { recognizer?.destroy() } catch (_: Exception) {}
        onDeviceActive = useOnDevice && canOnDevice()
        recognizer = (if (onDeviceActive && Build.VERSION.SDK_INT >= 33)
            SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
        else SpeechRecognizer.createSpeechRecognizer(ctx)).apply {
            setRecognitionListener(listener)
        }
    }

    private fun deliver(text: String) {
        if (delivered) return
        val t = text.trim()
        if (t.isEmpty()) return
        delivered = true
        main.removeCallbacks(earlyFinish)
        main.removeCallbacks(stablePartial)
        val earMs = if (speechEndedAt > 0) SystemClock.elapsedRealtime() - speechEndedAt else 0
        onHeard(t, listenLang, earMs, if (peakRms < -50f) 99f else peakRms - noiseRms)   // no level data: let it through
    }

    // Sent shortly after end of speech if the final result is slow.
    private val earlyFinish = Runnable { deliver(partial) }
    // Sent if the partial text stops changing for a while (recognizer didn't notice the pause).
    private val stablePartial = Runnable {
        if (!delivered && partial.isNotBlank()) {
            speechEndedAt = SystemClock.elapsedRealtime()
            onUserStoppedTalking()
            deliver(partial)
            try { recognizer?.cancel() } catch (_: Exception) {}
            busy = false
            onListeningChanged(false)
            startListeningSoon(150)
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            lastCallbackAt = SystemClock.elapsedRealtime()
            partial = ""; delivered = false; speechEndedAt = 0
            peakRms = -100f; inSpeech = false
            onListeningChanged(true)
        }
        override fun onBeginningOfSpeech() { lastCallbackAt = SystemClock.elapsedRealtime(); inSpeech = true }
        override fun onRmsChanged(rmsdB: Float) {
            lastCallbackAt = SystemClock.elapsedRealtime()
            // loudness: room noise (between utterances) vs. the loudest moment of this utterance.
            // Someone talking TO the robot, close by, is much louder than people chatting across the room.
            if (!inSpeech) noiseRms = noiseRms * 0.95f + rmsdB * 0.05f
            if (rmsdB > peakRms) peakRms = rmsdB
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            lastCallbackAt = SystemClock.elapsedRealtime()
            speechEndedAt = lastCallbackAt
            if (partial.isNotBlank()) {
                onUserStoppedTalking()
                main.removeCallbacks(stablePartial)
                main.postDelayed(earlyFinish, 350)
            }
        }
        override fun onError(error: Int) {
            lastCallbackAt = SystemClock.elapsedRealtime()
            busy = false
            onListeningChanged(false)
            main.removeCallbacks(stablePartial)
            if (!delivered && partial.isNotBlank()) deliver(partial)
            when (error) {
                // offline model missing for this language -> use the online recognizer
                12, 13 -> { useOnDevice = false; createRecognizer(); startListeningSoon(200) }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> { createRecognizer(); startListeningSoon(400) }
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> startListeningSoon(50)
                SpeechRecognizer.ERROR_CLIENT -> startListeningSoon(250)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> startListeningSoon(5000)
                else -> { createRecognizer(); startListeningSoon(800) }   // network/server trouble
            }
        }
        override fun onResults(results: Bundle?) {
            lastCallbackAt = SystemClock.elapsedRealtime()
            busy = false
            onListeningChanged(false)
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
            deliver(if (!text.isNullOrEmpty()) text else partial)
            startListeningSoon(50)
        }
        override fun onPartialResults(partialResults: Bundle?) {
            lastCallbackAt = SystemClock.elapsedRealtime()
            val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!p.isNullOrBlank() && p != partial) {
                partial = p
                onPartial(p)
                main.removeCallbacks(stablePartial)
                main.postDelayed(stablePartial, 1100)
            }
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private val startRunnable = Runnable {
        val r = recognizer ?: return@Runnable
        if (!listenEnabled || speaking) return@Runnable
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, listenLang)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 600L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 15_000L)
            if (Build.VERSION.SDK_INT >= 33) putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_LATENCY)
        }
        try {
            busy = true
            lastCallbackAt = SystemClock.elapsedRealtime()
            r.startListening(i)
        } catch (e: Exception) {
            busy = false
            createRecognizer()
            startListeningSoon(1000)
        }
    }

    // Ears got stuck (no callback for a long time) -> rebuild and restart.
    private val watchdog: Runnable = object : Runnable {
        override fun run() {
            val quietFor = SystemClock.elapsedRealtime() - lastCallbackAt
            if (listenEnabled && !speaking && quietFor > 12_000) {
                createRecognizer()
                startListeningSoon(100)
            }
            main.postDelayed(this, 4000)
        }
    }

    fun startListeningSoon(delayMs: Long) {
        main.removeCallbacks(startRunnable)
        main.postDelayed(startRunnable, delayMs)
    }

    fun setListening(enabled: Boolean, lang: String? = null) {
        listenEnabled = enabled
        if (lang != null && lang != listenLang) {
            listenLang = lang
            useOnDevice = true          // try offline again for the new language
            createRecognizer()
        }
        if (enabled) startListeningSoon(150) else { main.removeCallbacks(startRunnable); recognizer?.cancel() }
    }

    fun speak(text: String, lang: String?) {
        val t = tts ?: return
        if (!ttsReady || text.isBlank()) return
        speaking = true
        main.removeCallbacks(startRunnable)
        main.removeCallbacks(stablePartial)
        main.removeCallbacks(earlyFinish)
        try { recognizer?.cancel() } catch (_: Exception) {}
        busy = false
        onListeningChanged(false)
        t.language = if (lang != null && lang.startsWith("hi")) Locale("hi", "IN") else Locale("en", "IN")
        t.setPitch(pitch)
        t.setSpeechRate(rate)
        t.speak(text, TextToSpeech.QUEUE_ADD, null, "u" + System.nanoTime())
    }

    fun stopSpeaking() {
        tts?.stop()
        speaking = false
        startListeningSoon(150)
    }

    fun chirp(kind: String = "ack") {
        val g = tone ?: return
        when (kind) {
            "ack" -> g.startTone(ToneGenerator.TONE_PROP_ACK, 120)
            "happy" -> g.startTone(ToneGenerator.TONE_CDMA_HIGH_L, 150)
            "hmm" -> g.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 160)
            "angry" -> g.startTone(ToneGenerator.TONE_CDMA_LOW_SS, 200)
            else -> g.startTone(ToneGenerator.TONE_PROP_BEEP, 100)
        }
    }

    private fun muteBeeps(mute: Boolean) {
        val dir = if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
        for (s in intArrayOf(AudioManager.STREAM_SYSTEM, AudioManager.STREAM_NOTIFICATION)) {
            try { audio.adjustStreamVolume(s, dir, 0) } catch (_: Exception) {}
        }
    }

    fun shutdown() {
        main.removeCallbacksAndMessages(null)
        try { recognizer?.destroy() } catch (_: Exception) {}
        tts?.shutdown()
        tone?.release()
        muteBeeps(false)
    }
}
