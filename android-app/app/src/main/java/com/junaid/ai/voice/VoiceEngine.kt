package com.junaid.ai.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

enum class VoiceState {
    IDLE,
    LISTENING,
    PROCESSING,
    SPEAKING
}

enum class VoiceGender(val key: String, val label: String) {
    FEMALE("female", "Female"),
    MALE("male", "Male");

    companion object {
        fun fromKey(key: String?): VoiceGender {
            return if (key.equals("male", ignoreCase = true)) MALE else FEMALE
        }
    }
}

/**
 * Natural Voice Engine for JUNAID AI.
 * - Executes ALL SpeechRecognizer operations safely on the Android main thread.
 * - Supports Male / Female / Auto TTS voice selection using Android's installed voices.
 * - Full-answer chunked TTS below getMaxSpeechInputLength() so long answers never get cut off.
 * - Clear listening, processing, speaking states, and human-readable speech error messages.
 */
class VoiceEngine(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var cachedVoices: List<Voice> = emptyList()
    private var lastAppliedLocaleTag: String = ""
    private var lastAppliedGender: VoiceGender? = null
    private var speechRate = 0.98f
    private var activeLocale: Locale = Locale("en", "IN")
    private var voiceGender: VoiceGender = VoiceGender.FEMALE

    private val _state = MutableStateFlow(VoiceState.IDLE)
    val state: StateFlow<VoiceState> = _state

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript

    private val _rmsDb = MutableStateFlow(0f)
    val rmsDb: StateFlow<Float> = _rmsDb

    private val _voiceDescription = MutableStateFlow("Default device voice")
    val voiceDescription: StateFlow<String> = _voiceDescription

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true
                cachedVoices = runCatching { tts?.voices?.toList().orEmpty() }.getOrDefault(emptyList())
                applyVoicePreferences(activeLocale, force = true)
            } else {
                ttsReady = false
                _voiceDescription.value = "Text-to-Speech unavailable on this device"
            }
        }
    }

    fun setLanguage(code: String) {
        activeLocale = when (code.lowercase()) {
            "hindi" -> Locale("hi", "IN")
            "hinglish" -> Locale("hi", "IN")
            "urdu" -> Locale("ur", "PK")
            "arabic" -> Locale("ar", "SA")
            "english" -> Locale.US
            else -> Locale("en", "IN")
        }
        if (ttsReady) {
            applyVoicePreferences(activeLocale)
        }
    }

    fun setSpeed(rate: Float) {
        speechRate = rate.coerceIn(0.7f, 1.5f)
        if (ttsReady) {
            runCatching { tts?.setSpeechRate(speechRate) }
        }
    }

    fun setVoiceGender(gender: VoiceGender) {
        if (voiceGender == gender && lastAppliedGender == gender) return
        voiceGender = gender
        if (ttsReady) {
            applyVoicePreferences(activeLocale, force = true)
        }
    }

    fun getVoiceGender(): VoiceGender = voiceGender

    private fun applyVoicePreferences(locale: Locale, force: Boolean = false) {
        val engine = tts ?: return
        val tag = locale.toLanguageTag()
        if (!force && tag == lastAppliedLocaleTag && voiceGender == lastAppliedGender) {
            return
        }
        runCatching {
            val langResult = engine.setLanguage(locale)
            val effectiveLocale = if (langResult == TextToSpeech.LANG_MISSING_DATA ||
                langResult == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                engine.setLanguage(Locale.US)
                Locale.US
            } else {
                locale
            }
            engine.setSpeechRate(speechRate)

            if (cachedVoices.isEmpty()) {
                cachedVoices = runCatching { engine.voices?.toList().orEmpty() }.getOrDefault(emptyList())
            }
            val matchingLocaleVoices = cachedVoices.filter {
                it.locale.language.equals(effectiveLocale.language, ignoreCase = true)
            }.ifEmpty { cachedVoices }

            val picked = if (matchingLocaleVoices.isNotEmpty()) {
                pickVoiceForGender(matchingLocaleVoices, voiceGender)
            } else null

            if (picked != null) {
                engine.voice = picked
                engine.setPitch(if (voiceGender == VoiceGender.FEMALE) 1.03f else 0.94f)
                _voiceDescription.value = "${voiceGender.label} (${picked.locale.displayLanguage})"
            } else {
                // Single-voice device fallback: subtle natural warmth without robotic extremes.
                engine.setPitch(if (voiceGender == VoiceGender.MALE) 0.90f else 1.08f)
                _voiceDescription.value = "${voiceGender.label} tone (${effectiveLocale.displayLanguage})"
            }
            lastAppliedLocaleTag = tag
            lastAppliedGender = voiceGender
        }
    }

    private fun pickVoiceForGender(voices: List<Voice>, gender: VoiceGender): Voice? {
        val sorted = voices.sortedWith(
            compareBy<Voice> { it.isNetworkConnectionRequired }
                .thenByDescending { it.quality }
        )
        val maleTokens = listOf(
            "male", "man", "boy", "#male", "-m-",
            "iom", "iol", "iob", "iod", "tpd", "hid", "hie", "ene", "end", "urd-m", "arn",
            "en-us-x-iom", "en-us-x-iol", "en-us-x-iob", "en-in-x-ene", "en-in-x-end",
            "hi-in-x-hid", "hi-in-x-hie", "hi-in-x-hif"
        )
        val femaleTokens = listOf(
            "female", "woman", "girl", "#female", "-f-",
            "sfg", "sfb", "sfc", "tpf", "tpc", "hia", "hic", "ena", "enc", "cfn", "ard", "are",
            "en-us-x-sfg", "en-us-x-tpf", "en-us-x-tpc", "en-in-x-ena", "en-in-x-enc",
            "hi-in-x-hia", "hi-in-x-hic", "ur-pk-x-cfn", "ar-xa-x-ard", "ar-xa-x-are"
        )

        return sorted.firstOrNull { v ->
            val n = v.name.lowercase()
            val feats = v.features.joinToString(" ").lowercase()
            if (gender == VoiceGender.MALE) {
                maleTokens.any { n.contains(it) || feats.contains(it) } &&
                    !n.contains("female") && !feats.contains("female")
            } else {
                femaleTokens.any { n.contains(it) || feats.contains(it) } &&
                    !n.contains("-male") && !n.contains("#male")
            }
        }
    }

    fun startListening(
        onFinalResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        mainHandler.post {
            interruptSpeakingInternal()
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                _state.value = VoiceState.IDLE
                onError("Speech recognition service is unavailable on this device. Install or enable Google Speech Services.")
                return@post
            }

            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = null

            runCatching {
                val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        _state.value = VoiceState.LISTENING
                        _partialTranscript.value = ""
                    }

                    override fun onBeginningOfSpeech() {}

                    override fun onRmsChanged(rmsdB: Float) {
                        _rmsDb.value = rmsdB.coerceIn(0f, 12f) / 12f
                    }

                    override fun onBufferReceived(buffer: ByteArray?) {}

                    override fun onEndOfSpeech() {
                        _state.value = VoiceState.PROCESSING
                    }

                    override fun onError(error: Int) {
                        _rmsDb.value = 0f
                        _state.value = VoiceState.IDLE
                        val msg = when (error) {
                            SpeechRecognizer.ERROR_AUDIO -> "Microphone audio error. Close other apps using the mic and retry."
                            SpeechRecognizer.ERROR_CLIENT -> "Speech recognizer was interrupted. Tap Speak to try again."
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required. Enable it in Android App Settings."
                            SpeechRecognizer.ERROR_NETWORK -> "Network connection required for speech recognition."
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech network request timed out. Check your internet."
                            SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that clearly. Please speak again."
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer is busy. Wait a second and tap Speak again."
                            SpeechRecognizer.ERROR_SERVER -> "Speech recognition server error. Try again shortly."
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard. Tap Speak and try again."
                            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "Too many speech requests. Wait a moment and retry."
                            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "Selected speech language isn't supported on this device. Switch to Auto or English."
                            else -> "Speech recognition error ($error)."
                        }
                        onError(msg)
                    }

                    override fun onResults(results: Bundle?) {
                        _rmsDb.value = 0f
                        val text = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            .orEmpty()
                        _partialTranscript.value = text
                        if (text.isNotBlank()) {
                            _state.value = VoiceState.PROCESSING
                            onFinalResult(text)
                        } else {
                            _state.value = VoiceState.IDLE
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            .orEmpty()
                        if (partial.isNotBlank()) _partialTranscript.value = partial
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, activeLocale.toLanguageTag())
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                }
                speechRecognizer = recognizer
                _state.value = VoiceState.LISTENING
                recognizer.startListening(intent)
            }.onFailure { err ->
                _state.value = VoiceState.IDLE
                onError("Could not start microphone listening: ${err.message ?: "Speech error"}")
            }
        }
    }

    fun speak(text: String, onFinished: () -> Unit = {}) {
        mainHandler.post {
            if (!ttsReady || text.isBlank()) {
                _state.value = VoiceState.IDLE
                onFinished()
                return@post
            }
            val clean = sanitizeForSpeech(text)
            if (clean.isEmpty()) {
                _state.value = VoiceState.IDLE
                onFinished()
                return@post
            }

            val hasDevanagari = Regex("[\\u0900-\\u097F]").containsMatchIn(clean)
            val hasArabic = Regex("[\\u0600-\\u06FF]").containsMatchIn(clean)
            val hasHinglish = Regex(
                "\\b(haan|nahi|kya|kaise|karo|karungi|karunga|bataungi|bataunga|rahi|raha|dungi|dunga|karti|karta|hoon|hai|aap|aapka|aapke|mera|theek|bilkul|abhi|chalo|accha|samajh|karna|chahiye|ji|boss|zaroor|shukriya|meherbani)\\b",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(clean)
            val targetLocale = when {
                hasDevanagari || hasHinglish -> Locale("hi", "IN")
                hasArabic -> Locale("ur", "PK")
                else -> activeLocale
            }
            applyVoicePreferences(targetLocale)

            // Keep every queued TTS chunk <= 900 chars so Android OEM engines NEVER silently truncate mid-sentence
            val engineLimit = runCatching { TextToSpeech.getMaxSpeechInputLength() - 150 }
                .getOrDefault(900)
                .coerceIn(450, 900)
            val chunks = mutableListOf<String>()
            var remaining = clean
            while (remaining.length > engineLimit) {
                val slice = remaining.substring(0, engineLimit)
                val breakAt = listOf(
                    slice.lastIndexOf(". "),
                    slice.lastIndexOf("। "),
                    slice.lastIndexOf("۔ "),
                    slice.lastIndexOf("? "),
                    slice.lastIndexOf("! "),
                    slice.lastIndexOf('\n'),
                    slice.lastIndexOf(", "),
                    slice.lastIndexOf(' ')
                ).maxOrNull() ?: -1
                val cut = if (breakAt > 180) breakAt + 1 else engineLimit
                val part = remaining.substring(0, cut).trim()
                if (part.isNotEmpty() && Regex("[\\p{L}\\p{N}]").containsMatchIn(part)) {
                    chunks.add(part)
                }
                remaining = remaining.substring(cut).trim()
            }
            if (remaining.isNotEmpty() && Regex("[\\p{L}\\p{N}]").containsMatchIn(remaining)) {
                chunks.add(remaining)
            }
            if (chunks.isEmpty()) {
                _state.value = VoiceState.IDLE
                onFinished()
                return@post
            }

            val baseId = "junaid_${System.nanoTime()}"
            var remainingCount = chunks.size
            var finishedFired = false
            val completeOnce = {
                if (!finishedFired) {
                    finishedFired = true
                    mainHandler.post {
                        _state.value = VoiceState.IDLE
                        onFinished()
                    }
                }
            }

            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {
                    if (id?.startsWith(baseId) == true) {
                        mainHandler.post { _state.value = VoiceState.SPEAKING }
                    }
                }

                override fun onDone(id: String?) {
                    if (id?.startsWith(baseId) == true) {
                        remainingCount -= 1
                        if (remainingCount <= 0) completeOnce()
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) {
                    if (id?.startsWith(baseId) == true) {
                        remainingCount -= 1
                        if (remainingCount <= 0) completeOnce()
                    }
                }
            })

            _state.value = VoiceState.SPEAKING
            chunks.forEachIndexed { idx, chunk ->
                val queueMode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                if (idx > 0) {
                    runCatching { tts?.playSilentUtterance(150L, TextToSpeech.QUEUE_ADD, "pause_${baseId}_$idx") }
                }
                tts?.speak(chunk, queueMode, null, "${baseId}_$idx")
            }
        }
    }

    private fun sanitizeForSpeech(raw: String): String {
        return raw
            .replace(Regex("```[\\s\\S]*?```"), " code block. ")
            .replace(Regex("https?://\\S+"), " link ")
            .replace(Regex("[*_`#~>|]"), " ")
            .replace(Regex("^\\s*[-•+]\\s+", RegexOption.MULTILINE), "")
            .replace(Regex("\\n{2,}"), ". ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun interruptSpeakingInternal() {
        runCatching { tts?.stop() }
        if (_state.value == VoiceState.SPEAKING) {
            _state.value = VoiceState.IDLE
        }
    }

    fun interruptSpeaking() {
        mainHandler.post { interruptSpeakingInternal() }
    }

    fun stopAll() {
        mainHandler.post {
            runCatching {
                speechRecognizer?.cancel()
                speechRecognizer?.destroy()
            }
            speechRecognizer = null
            runCatching { tts?.stop() }
            _rmsDb.value = 0f
            _state.value = VoiceState.IDLE
        }
    }

    fun release() {
        mainHandler.post {
            runCatching {
                speechRecognizer?.cancel()
                speechRecognizer?.destroy()
            }
            speechRecognizer = null
            runCatching {
                tts?.stop()
                tts?.shutdown()
            }
            tts = null
            _rmsDb.value = 0f
            _state.value = VoiceState.IDLE
            mainHandler.removeCallbacksAndMessages(null)
        }
    }
}
