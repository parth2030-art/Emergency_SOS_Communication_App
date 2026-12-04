package com.example.emergencysoscommunicationapp

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.UUID

/**
 * Coordinates offline SpeechRecognizer and TextToSpeech for EmergencyAssistantActivity
 * while strictly protecting AudioRecordingManager's active MediaRecorder session.
 */
class AssistantVoiceManager(
    context: Context,
    private val listener: VoiceEventListener
) {

    enum class VoiceState {
        WAITING_FOR_RECORDING,
        IDLE,
        SPEAKING,
        LISTENING,
        PROCESSING,
        UNAVAILABLE
    }

    enum class StartBlockReason {
        NONE,
        RECORDING_ACTIVE,
        SOS_NOT_ACTIVE,
        ALREADY_LISTENING,
        MIC_PERMISSION_MISSING,
        RECOGNIZER_UNAVAILABLE
    }

    data class VoiceStartCheck(
        val allowed: Boolean,
        val reason: StartBlockReason = StartBlockReason.NONE
    )

    interface VoiceEventListener {
        fun onVoiceStateChanged(state: VoiceState, statusMessage: String)
        fun onPartialSpeechResult(partialText: String)
        fun onFinalSpeechResult(transcript: String)
        fun onSpeechRecognitionError(errorMessage: String, isLanguageUnavailable: Boolean)
        fun onTtsLanguageFallback(notice: String?)
    }

    companion object {
        private const val TAG = "AssistantVoiceMgr"
        const val ACTION_VOICE_SIREN_DUCK = "com.example.emergencysoscommunicationapp.ACTION_VOICE_SIREN_DUCK"
        const val EXTRA_DUCK_SIREN = "duck_siren"
        const val PROMPT_DESCRIBE_EMERGENCY = "Please tell me what happened. Describe your emergency."

        fun canStartSpeechRecognition(
            isRecordingActive: Boolean,
            isSosSessionActive: Boolean,
            isRecognitionAlreadyActive: Boolean,
            hasMicPermission: Boolean,
            isRecognizerAvailable: Boolean,
            allowManualWhenSosInactive: Boolean = false
        ): VoiceStartCheck {
            if (isRecordingActive) {
                return VoiceStartCheck(false, StartBlockReason.RECORDING_ACTIVE)
            }
            if (!isSosSessionActive && !allowManualWhenSosInactive) {
                return VoiceStartCheck(false, StartBlockReason.SOS_NOT_ACTIVE)
            }
            if (isRecognitionAlreadyActive) {
                return VoiceStartCheck(false, StartBlockReason.ALREADY_LISTENING)
            }
            if (!hasMicPermission) {
                return VoiceStartCheck(false, StartBlockReason.MIC_PERMISSION_MISSING)
            }
            if (!isRecognizerAvailable) {
                return VoiceStartCheck(false, StartBlockReason.RECOGNIZER_UNAVAILABLE)
            }
            return VoiceStartCheck(true, StartBlockReason.NONE)
        }

        fun toBcp47LanguageTag(languageCode: String?): String {
            return when (languageCode?.trim()?.lowercase(Locale.ROOT)) {
                "hi" -> "hi-IN"
                "mr" -> "mr-IN"
                "gu" -> "gu-IN"
                "bn" -> "bn-IN"
                "ta" -> "ta-IN"
                "te" -> "te-IN"
                "kn" -> "kn-IN"
                "ml" -> "ml-IN"
                "pa" -> "pa-IN"
                "ur" -> "ur-PK"
                else -> "en-IN"
            }
        }

        fun resolveTtsLocale(
            requestedLanguageCode: String?,
            availabilityChecker: (Locale) -> Int
        ): Pair<Locale?, Boolean> {
            val primaryTag = toBcp47LanguageTag(requestedLanguageCode)
            val primaryLocale = Locale.forLanguageTag(primaryTag)
            if (availabilityChecker(primaryLocale) >= TextToSpeech.LANG_AVAILABLE) {
                return primaryLocale to false
            }
            val enIn = Locale.forLanguageTag("en-IN")
            if (availabilityChecker(enIn) >= TextToSpeech.LANG_AVAILABLE) {
                return enIn to (primaryTag != "en-IN")
            }
            if (availabilityChecker(Locale.US) >= TextToSpeech.LANG_AVAILABLE) {
                return Locale.US to (primaryTag != "en-IN")
            }
            return null to true
        }

        fun shouldSpeakGuidanceOnce(
            guidanceSignature: String,
            lastSpokenSignature: String?
        ): Boolean {
            if (guidanceSignature.isBlank()) return false
            return guidanceSignature != lastSpokenSignature
        }
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private var isTtsReady = false
    private var isListening = false
    private var isSpeaking = false
    private var isReleased = false
    private var pendingUtteranceCallback: (() -> Unit)? = null

    fun initializeTts() {
        if (isReleased || textToSpeech != null) return
        try {
            textToSpeech = TextToSpeech(appContext) { status ->
                if (isReleased) return@TextToSpeech
                if (status == TextToSpeech.SUCCESS) {
                    isTtsReady = true
                    textToSpeech?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            mainHandler.post {
                                if (!isReleased) {
                                    isSpeaking = true
                                    listener.onVoiceStateChanged(VoiceState.SPEAKING, "Speaking guidance...")
                                }
                            }
                        }

                        override fun onDone(utteranceId: String?) {
                            mainHandler.post {
                                isSpeaking = false
                                val cb = pendingUtteranceCallback
                                pendingUtteranceCallback = null
                                if (!isReleased) {
                                    listener.onVoiceStateChanged(VoiceState.IDLE, "Voice assistant ready.")
                                    cb?.invoke()
                                }
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            mainHandler.post {
                                isSpeaking = false
                                val cb = pendingUtteranceCallback
                                pendingUtteranceCallback = null
                                if (!isReleased) {
                                    listener.onVoiceStateChanged(VoiceState.IDLE, "Voice output finished.")
                                    cb?.invoke()
                                }
                            }
                        }
                    })
                } else {
                    isTtsReady = false
                    Log.w(TAG, "TextToSpeech initialization failed with status=$status")
                }
            }
        } catch (e: Exception) {
            isTtsReady = false
            Log.w(TAG, "TextToSpeech engine unavailable: ${e.message}")
        }
    }

    fun speak(
        text: String,
        languageCode: String,
        onComplete: (() -> Unit)? = null
    ) {
        if (isReleased || text.isBlank()) {
            onComplete?.invoke()
            return
        }
        if (AudioRecordingManager.isRecording) {
            // Never speak over an active emergency recording
            listener.onVoiceStateChanged(
                VoiceState.WAITING_FOR_RECORDING,
                "Voice interaction unlocks after emergency recording finishes."
            )
            return
        }
        if (!isTtsReady || textToSpeech == null) {
            listener.onTtsLanguageFallback("Voice output unavailable on this device. Reading text guidance.")
            onComplete?.invoke()
            return
        }

        stopSpeaking()
        val tts = textToSpeech ?: run {
            onComplete?.invoke()
            return
        }

        val (resolvedLocale, usedFallback) = resolveTtsLocale(languageCode) { locale ->
            try {
                tts.isLanguageAvailable(locale)
            } catch (_: Exception) {
                TextToSpeech.LANG_NOT_SUPPORTED
            }
        }

        if (resolvedLocale == null) {
            listener.onTtsLanguageFallback("Voice language unavailable on this device. Use manual text guidance.")
            onComplete?.invoke()
            return
        }

        if (usedFallback) {
            listener.onTtsLanguageFallback("Voice pack for selected language unavailable; using English voice.")
        } else {
            listener.onTtsLanguageFallback(null)
        }

        tts.language = resolvedLocale
        pendingUtteranceCallback = onComplete
        val utteranceId = UUID.randomUUID().toString()
        val result = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result == TextToSpeech.ERROR) {
            pendingUtteranceCallback = null
            isSpeaking = false
            onComplete?.invoke()
        }
    }

    fun stopSpeaking() {
        pendingUtteranceCallback = null
        isSpeaking = false
        try {
            textToSpeech?.stop()
        } catch (_: Exception) {
            // Ignore
        }
        if (!isReleased && !isListening && !AudioRecordingManager.isRecording) {
            listener.onVoiceStateChanged(VoiceState.IDLE, "Voice assistant ready.")
        }
    }

    fun startListening(
        languageCode: String,
        isSosSessionActive: Boolean,
        allowManualWhenSosInactive: Boolean = false
    ): StartBlockReason {
        if (isReleased) return StartBlockReason.RECOGNIZER_UNAVAILABLE

        val hasMicPermission = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val recognizerAvailable = try {
            SpeechRecognizer.isRecognitionAvailable(appContext)
        } catch (_: Exception) {
            false
        }

        val check = canStartSpeechRecognition(
            isRecordingActive = AudioRecordingManager.isRecording,
            isSosSessionActive = isSosSessionActive,
            isRecognitionAlreadyActive = isListening,
            hasMicPermission = hasMicPermission,
            isRecognizerAvailable = recognizerAvailable,
            allowManualWhenSosInactive = allowManualWhenSosInactive
        )

        if (!check.allowed) {
            when (check.reason) {
                StartBlockReason.RECORDING_ACTIVE ->
                    listener.onVoiceStateChanged(
                        VoiceState.WAITING_FOR_RECORDING,
                        "Voice interaction available after recording finishes."
                    )
                StartBlockReason.SOS_NOT_ACTIVE ->
                    listener.onVoiceStateChanged(
                        VoiceState.IDLE,
                        "SOS session stopped. Voice listening cancelled."
                    )
                StartBlockReason.MIC_PERMISSION_MISSING ->
                    listener.onVoiceStateChanged(
                        VoiceState.UNAVAILABLE,
                        "Microphone permission denied. Use manual emergency categories or Call 112."
                    )
                StartBlockReason.RECOGNIZER_UNAVAILABLE ->
                    listener.onVoiceStateChanged(
                        VoiceState.UNAVAILABLE,
                        "Speech recognition unavailable on this device. Use manual categories."
                    )
                else -> Unit
            }
            return check.reason
        }

        stopSpeaking()
        destroyRecognizer()

        try {
            val recognizer = SpeechRecognizer.createSpeechRecognizer(appContext)
            speechRecognizer = recognizer
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListening = true
                    listener.onVoiceStateChanged(VoiceState.LISTENING, "Listening... Describe your emergency.")
                }

                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    isListening = false
                    listener.onVoiceStateChanged(VoiceState.PROCESSING, "Processing speech...")
                }

                override fun onError(error: Int) {
                    isListening = false
                    val isLangError = error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_AUDIO -> "Microphone busy or audio error. Tap Retry Recognition."
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't catch that. Tap Retry Recognition or select a category."
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                            "Selected language speech recognition unavailable on this device. Use manual categories."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                            "Microphone permission needed for voice input. Use manual categories."
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                            "Speech service busy. Tap Retry Recognition."
                        else -> "Voice recognition unavailable. Tap Retry Recognition or choose a category."
                    }
                    listener.onVoiceStateChanged(
                        if (isLangError) VoiceState.UNAVAILABLE else VoiceState.IDLE,
                        msg
                    )
                    listener.onSpeechRecognitionError(msg, isLangError)
                }

                override fun onResults(results: Bundle?) {
                    isListening = false
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val best = matches?.firstOrNull()?.trim().orEmpty()
                    if (best.isEmpty()) {
                        listener.onVoiceStateChanged(
                            VoiceState.IDLE,
                            "No speech detected. Tap Retry Recognition or choose a category."
                        )
                        listener.onSpeechRecognitionError(
                            "No speech detected. Tap Retry Recognition or choose a category.",
                            false
                        )
                    } else {
                        listener.onVoiceStateChanged(VoiceState.IDLE, "Speech recognized.")
                        listener.onFinalSpeechResult(best)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isNotEmpty()) {
                        listener.onPartialSpeechResult(partial)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, toBcp47LanguageTag(languageCode))
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }

            isListening = true
            listener.onVoiceStateChanged(VoiceState.LISTENING, "Starting voice recognition...")
            recognizer.startListening(intent)
            return StartBlockReason.NONE
        } catch (e: Exception) {
            isListening = false
            destroyRecognizer()
            val msg = "Speech recognition unavailable on this device. Use manual categories."
            listener.onVoiceStateChanged(VoiceState.UNAVAILABLE, msg)
            listener.onSpeechRecognitionError(msg, false)
            return StartBlockReason.RECOGNIZER_UNAVAILABLE
        }
    }

    fun stopListening() {
        isListening = false
        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {
            // Ignore
        }
        destroyRecognizer()
    }

    fun stopAllVoiceActivity() {
        mainHandler.removeCallbacksAndMessages(null)
        stopListening()
        stopSpeaking()
        sendSirenDuckBroadcast(duck = false)
    }

    fun release() {
        isReleased = true
        stopAllVoiceActivity()
        try {
            textToSpeech?.shutdown()
        } catch (_: Exception) {
            // Ignore
        }
        textToSpeech = null
        isTtsReady = false
    }

    fun notifyVoiceActiveForSirenDuck(active: Boolean) {
        sendSirenDuckBroadcast(active)
    }

    private fun sendSirenDuckBroadcast(duck: Boolean) {
        try {
            val intent = Intent(ACTION_VOICE_SIREN_DUCK).apply {
                setPackage(appContext.packageName)
                putExtra(EXTRA_DUCK_SIREN, duck)
            }
            appContext.sendBroadcast(intent)
        } catch (_: Exception) {
            // Ignore
        }
    }

    private fun destroyRecognizer() {
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {
            // Ignore
        }
        speechRecognizer = null
    }
}
