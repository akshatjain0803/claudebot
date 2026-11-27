package com.akshat.claudebot

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Mouth + ears: cute high-pitched text-to-speech and continuous speech recognition.
 * Listening pauses while the robot speaks, so it doesn't hear itself.
 */
class Voice(
    private val ctx: Context,
    private val onHeard: (text: String, lang: String) -> Unit,
    private val onUserStoppedTalking: () -> Unit,
    private val onSpokenDone: () -> Unit,
    private val onListeningChanged: (Boolean) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var tone: ToneGenerator? = null
    private var hadPartial = false

    var listenLang = "en-IN"
    var listenEnabled = true
    @Volatile var speaking = false
        private set

    var pitch = 1.6f
    var rate = 1.08f

    fun init() {
        tone = try { ToneGenerator(AudioManager.STREAM_MUSIC, 60) } catch (e: Exception) { null }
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
                    startListeningSoon(350)
                }
            }
        })
        if (SpeechRecognizer.isRecognitionAvailable(ctx)) {
            createRecognizer()
            startListeningSoon(800)
        }
    }

    private fun createRecognizer() {
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(ctx).apply {
            setRecognitionListener(listener)
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            hadPartial = false
            onListeningChanged(true)
        }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            if (hadPartial) onUserStoppedTalking()
        }
        override fun onError(error: Int) {
            onListeningChanged(false)
            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT) {
                createRecognizer()
            }
            val quiet = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            startListeningSoon(if (quiet) 150 else 1000)
        }
        override fun onResults(results: Bundle?) {
            onListeningChanged(false)
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
            if (!text.isNullOrEmpty()) onHeard(text, listenLang)
            startListeningSoon(150)
        }
        override fun onPartialResults(partialResults: Bundle?) {
            val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!p.isNullOrBlank()) hadPartial = true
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
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
        }
        try { r.startListening(i) } catch (e: Exception) { startListeningSoon(1500) }
    }

    fun startListeningSoon(delayMs: Long) {
        main.removeCallbacks(startRunnable)
        main.postDelayed(startRunnable, delayMs)
    }

    fun setListening(enabled: Boolean, lang: String? = null) {
        listenEnabled = enabled
        if (lang != null) listenLang = lang
        if (enabled) startListeningSoon(200) else { main.removeCallbacks(startRunnable); recognizer?.cancel() }
    }

    fun speak(text: String, lang: String?) {
        val t = tts ?: return
        if (!ttsReady || text.isBlank()) return
        speaking = true
        main.removeCallbacks(startRunnable)
        recognizer?.cancel()
        onListeningChanged(false)
        t.language = when {
            lang == null -> Locale("en", "IN")
            lang.startsWith("hi") -> Locale("hi", "IN")
            else -> Locale("en", "IN")
        }
        t.setPitch(pitch)
        t.setSpeechRate(rate)
        t.speak(text, TextToSpeech.QUEUE_ADD, null, "u" + System.nanoTime())
    }

    fun stopSpeaking() {
        tts?.stop()
        speaking = false
        startListeningSoon(200)
    }

    /** Small pet sounds. */
    fun chirp(kind: String = "ack") {
        val g = tone ?: return
        when (kind) {
            "ack" -> g.startTone(ToneGenerator.TONE_PROP_ACK, 120)
            "happy" -> g.startTone(ToneGenerator.TONE_CDMA_HIGH_L, 150)
            "angry" -> g.startTone(ToneGenerator.TONE_CDMA_LOW_SS, 200)
            else -> g.startTone(ToneGenerator.TONE_PROP_BEEP, 100)
        }
    }

    fun shutdown() {
        main.removeCallbacks(startRunnable)
        recognizer?.destroy()
        tts?.shutdown()
        tone?.release()
    }
}
