package com.estudio.agentevoz

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

class SpeechManager(private val context: Context, private val strict: Boolean) {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ready = false
    private var generation = 0
    private val languages = listOf("es-CO", "es-MX", "es-ES", "es-US", "es")
    private var language = 0
    private var fallback = false
    var onResult: (String) -> Unit = {}
    var onError: (String) -> Unit = {}

    private fun fail(issue: Issue, message: String, code: Int? = null) {
        Diagnostics.incidents.record(issue, code = code)
        onError(message)
    }

    fun initTts(onReady: () -> Unit = {}) {
        tts = TextToSpeech(context) { status ->
            main.post {
                val engine = tts ?: return@post
                if (status == TextToSpeech.SUCCESS) {
                    val offline = engine.voices.orEmpty().filter {
                        it.locale.language == "es" && !it.isNetworkConnectionRequired &&
                            TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
                    }.maxByOrNull { it.locale.country == "CO" }
                    ready = when {
                        offline != null -> engine.setVoice(offline) == TextToSpeech.SUCCESS
                        strict -> false
                        else -> engine.setLanguage(Locale("es", "CO")) >= TextToSpeech.LANG_AVAILABLE
                    }
                    engine.setSpeechRate(0.85f)
                }
                if (!ready) fail(Issue.SINTESIS, "Instala una voz en español sin conexión.")
                else onReady()
            }
        }
    }

    fun speak(text: String, done: () -> Unit = {}) {
        stop()
        if (!ready) return fail(Issue.SINTESIS, "La voz en español aún no está disponible.")
        val id = generation.toString()
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) {
                main.postDelayed({ if (utteranceId == id && generation.toString() == id) done() }, 250)
            }
            @Suppress("OVERRIDE_DEPRECATION")
            override fun onError(utteranceId: String?) {
                main.post { if (utteranceId == id && generation.toString() == id) fail(Issue.SINTESIS, "Falló la voz.") }
            }
        })
        if (tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) fail(Issue.SINTESIS, "Falló la voz.")
    }

    fun listen() = startListening(retried = false)

    private fun startListening(retried: Boolean) {
        stop()
        if (!ready) return fail(Issue.SINTESIS, "Espera a que esté disponible la voz en español.")
        val id = generation
        try {
            val local = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            val engine = when {
                Build.VERSION.SDK_INT >= 31 && local && !fallback -> SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                strict || !SpeechRecognizer.isRecognitionAvailable(context) ->
                    return fail(Issue.SERVICIO_VOZ, "Falta reconocimiento local en español.")
                else -> SpeechRecognizer.createSpeechRecognizer(context)
            }
            recognizer = engine
            val source = if (local && !fallback) Issue.RECONOCIMIENTO_LOCAL else Issue.RECONOCIMIENTO_SISTEMA
            engine.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
                override fun onError(error: Int) {
                    if (id != generation) return
                    if (source == Issue.RECONOCIMIENTO_LOCAL && !retried &&
                        error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED) {
                        stop()
                        val retry = generation
                        main.postDelayed({ if (generation == retry) startListening(retried = true) }, 650)
                        return
                    }
                    if (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) {
                        if (language < languages.lastIndex) {
                            language++
                            return startListening(retried)
                        }
                    }
                    if (local && !strict && !fallback && error in setOf(
                            SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_SERVER,
                            SpeechRecognizer.ERROR_SERVER_DISCONNECTED, SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, SpeechRecognizer.ERROR_NETWORK,
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT
                        )) {
                        fallback = true
                        language = 0
                        stop()
                        val retry = generation
                        main.postDelayed({ if (generation == retry) startListening(retried) }, 350)
                        return
                    }
                    stop()
                    // El silencio al finalizar un turno de escucha automática es normal.
                    if (error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) Diagnostics.incidents.record(source, code = error)
                    this@SpeechManager.onError(when (error) {
                        1, 2 -> "Falló la red del reconocimiento de voz. Comprueba el español sin conexión."
                        3 -> "No pude grabar. Revisa el acceso al micrófono."
                        4, 5, 11 -> "Falló el reconocimiento de Android ($error). Revisa el servicio de voz y el idioma."
                        6, 7 -> "No escuché bien. Toca el micrófono para repetir."
                        8 -> "El micrófono está ocupado. Cierra otras aplicaciones de voz."
                        9 -> "Falta permiso de micrófono."
                        12, 13 -> "Descarga español para reconocimiento sin conexión."
                        else -> "Error de voz ($error)."
                    })
                }
                override fun onResults(results: Bundle?) {
                    if (id != generation) return
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    stop()
                    if (text.isNullOrBlank()) fail(source, "No entendí.", SpeechRecognizer.ERROR_NO_MATCH) else onResult(text)
                }
            })
            engine.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languages[language])
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, strict || (local && !fallback))
            })
        } catch (_: RuntimeException) {
            stop()
            fail(Issue.SERVICIO_VOZ, "No se pudo iniciar el reconocimiento.")
        }
    }

    fun stop() {
        generation++
        recognizer?.cancel()
        recognizer?.destroy()
        recognizer = null
        tts?.stop()
    }

    fun shutdown() {
        stop()
        main.removeCallbacksAndMessages(null)
        tts?.shutdown()
        tts = null
        ready = false
    }
}
