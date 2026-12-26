package com.amgai.core

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Arabic/English Voice recognition, TTS speech reply, and conversational command router.
 * Allows controlling autonomous gameplay, training, evolution, diagnostics, and APK building by voice or chat.
 */
class VoiceCommandManager(
    private val context: Context,
    private val onCommandText: (String) -> Unit,
    private val onStatusMessage: (String) -> Unit
) : TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = TextToSpeech(context, this)
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var recognitionSession = 0

    override fun onInit(status: Int) {
        val engine = tts ?: return
        if (status == TextToSpeech.SUCCESS) {
            val res = engine.setLanguage(Locale("ar"))
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.language = Locale.US
            }
            ttsReady = true
        }
    }

    fun speak(message: String) {
        if (ttsReady) {
            tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "amgai_${System.currentTimeMillis()}")
        }
    }

    fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            onStatusMessage("التعرف الصوتي غير متوفر على هذا الجهاز حالياً — يمكنك كتابة الأمر مباشرة في المحادثة.")
            return
        }
        stopListening()
        val session = ++recognitionSession
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (session == recognitionSession) onStatusMessage("أستمع الآن...")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    if (session == recognitionSession) onStatusMessage("جارٍ معالجة الأمر...")
                }
                override fun onError(error: Int) {
                    if (session == recognitionSession) {
                        onStatusMessage("تعذر التقاط الصوت (رمز $error).")
                    }
                }
                override fun onResults(results: Bundle?) {
                    if (session != recognitionSession) return
                    val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!best.isNullOrBlank()) onCommandText(best)
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-IQ")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        runCatching { recognizer?.startListening(intent) }
            .onFailure {
                if (session == recognitionSession) {
                    onStatusMessage("تعذر تشغيل الميكروفون: ${it.message}")
                }
            }
    }

    fun stopListening() {
        // Invalidate callbacks before cancellation/destruction; Android may
        // deliver a queued result after cancel() has returned.
        recognitionSession += 1
        val activeRecognizer = recognizer
        recognizer = null
        if (activeRecognizer != null) {
            runCatching { activeRecognizer.cancel() }
            runCatching { activeRecognizer.destroy() }
        }
    }

    fun release() {
        stopListening()
        ttsReady = false
        tts?.stop()
        tts?.shutdown()
        tts = null
    }
}
