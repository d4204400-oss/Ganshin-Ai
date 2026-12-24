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

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale("ar"))
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.language = Locale.US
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
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = onStatusMessage("أستمع الآن...")
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() = onStatusMessage("جارٍ معالجة الأمر...")
                override fun onError(error: Int) = onStatusMessage("تعذر التقاط الصوت (رمز $error).")
                override fun onResults(results: Bundle?) {
                    val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!best.isNullOrBlank()) {
                        onCommandText(best)
                    }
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
            .onFailure { onStatusMessage("تعذر تشغيل الميكروفون: ${it.message}") }
    }

    fun stopListening() {
        val activeRecognizer = recognizer ?: return
        recognizer = null
        // Cancel first so a late recognition callback cannot be treated as a
        // fresh user command after the activity has moved to the background.
        runCatching { activeRecognizer.cancel() }
        runCatching { activeRecognizer.destroy() }
    }

    fun release() {
        stopListening()
        ttsReady = false
        tts?.stop()
        tts?.shutdown()
        tts = null
    }
}
