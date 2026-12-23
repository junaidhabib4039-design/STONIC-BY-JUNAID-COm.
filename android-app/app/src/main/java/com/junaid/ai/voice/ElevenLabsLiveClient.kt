package com.junaid.ai.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.junaid.ai.BuildConfig
import com.junaid.ai.security.SecureVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class ElevenLabsStatus(
    val configured: Boolean = false,
    val liveAgentConfigured: Boolean = false
)

/**
 * Official ElevenLabs Conversational AI Real-Time WebSocket + Streaming TTS Client.
 *
 * Security guarantee:
 * - Zero secret API keys are stored inside the Android app or BuildConfig.
 * - Requests short-lived signed WebSocket URLs and TTS audio strictly through your
 *   configured HTTPS backend proxy (/api/elevenlabs/signed-url and /api/elevenlabs/tts),
 *   which holds ELEVENLABS_API_KEY exclusively on the server.
 *
 * Supports Hindi ("hi"), Urdu ("ur"), and English ("en") real-time conversations with
 * barge-in interruption, ping/pong keep-alive, dynamic output sample rate handling,
 * and smooth graceful fallback to existing Gemini/Android voice engines.
 */
class ElevenLabsLiveClient(
    private val context: Context,
    private val vault: SecureVault
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val wsClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val audioLock = Any()
    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var currentOutputSampleRate: Int = 16000
    private var recordJob: Job? = null
    private var mediaPlayer: MediaPlayer? = null
    private var activeTempAudioFile: File? = null
    private var userStopped = false

    private var cachedStatus: ElevenLabsStatus? = null
    private var cachedStatusAtMs: Long = 0L

    private val _isConnecting = MutableStateFlow(false)
    val isConnecting: StateFlow<Boolean> = _isConnecting

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected

    private val _aiSpeaking = MutableStateFlow(false)
    val aiSpeaking: StateFlow<Boolean> = _aiSpeaking

    private val _liveUserText = MutableStateFlow("")
    val liveUserText: StateFlow<String> = _liveUserText

    private val _liveAiText = MutableStateFlow("")
    val liveAiText: StateFlow<String> = _liveAiText

    /**
     * Resolves the non-secret HTTPS backend proxy base URL.
     * Prefers SecureVault's saved HTTPS Backend URL, otherwise falls back to
     * optional non-secret BuildConfig.ELEVENLABS_PROXY_URL from local.properties.
     */
    fun getProxyBaseUrl(): String {
        val fromVault = vault.getBackendUrl().trim().trimEnd('/')
        if (isValidHttpsProxy(fromVault)) return fromVault
        val fromBuild = BuildConfig.ELEVENLABS_PROXY_URL.trim().trimEnd('/')
        if (isValidHttpsProxy(fromBuild)) return fromBuild
        return ""
    }

    fun hasProxyUrl(): Boolean = getProxyBaseUrl().isNotEmpty()

    private fun isValidHttpsProxy(url: String): Boolean {
        return url.startsWith("https://", ignoreCase = true) && !url.contains(" ")
    }

    suspend fun checkStatus(forceRefresh: Boolean = false): ElevenLabsStatus = withContext(Dispatchers.IO) {
        val base = getProxyBaseUrl()
        if (base.isEmpty()) return@withContext ElevenLabsStatus()
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedStatus != null && (now - cachedStatusAtMs) < 60_000L) {
            return@withContext cachedStatus!!
        }
        val status = runCatching {
            val req = Request.Builder()
                .url("$base/api/elevenlabs/status")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use ElevenLabsStatus()
                val raw = resp.body?.string().orEmpty()
                val json = JSONObject(raw)
                ElevenLabsStatus(
                    configured = json.optBoolean("configured", false),
                    liveAgentConfigured = json.optBoolean("liveAgentConfigured", false)
                )
            }
        }.getOrDefault(ElevenLabsStatus())
        cachedStatus = status
        cachedStatusAtMs = now
        status
    }

    /**
     * Starts an official ElevenLabs Conversational AI real-time bidirectional voice session
     * via a short-lived signed WebSocket URL fetched from your HTTPS backend server.
     */
    @SuppressLint("MissingPermission")
    fun startLiveSession(
        scope: CoroutineScope,
        languagePreference: String,
        voiceGender: VoiceGender,
        systemPrompt: String,
        onError: (String) -> Unit
    ) {
        userStopped = false
        cleanupLiveTransportOnly()
        stopTtsPlayback()

        val base = getProxyBaseUrl()
        if (base.isEmpty()) {
            onError("ElevenLabs server URL is not configured yet. Using default live voice.")
            return
        }

        _isConnecting.value = true
        scope.launch {
            val signedUrlRes = withContext(Dispatchers.IO) { fetchSignedUrl(base) }
            if (userStopped) {
                _isConnecting.value = false
                return@launch
            }
            signedUrlRes.onFailure { err ->
                _isConnecting.value = false
                onError(err.message ?: "Could not connect to ElevenLabs Live Voice.")
            }.onSuccess { signedUrl ->
                openConversationalWebSocket(
                    scope = scope,
                    signedUrl = signedUrl,
                    languageCode = toElevenLabsLanguageCode(languagePreference),
                    voiceGender = voiceGender,
                    systemPrompt = systemPrompt,
                    onError = onError
                )
            }
        }
    }

    private fun fetchSignedUrl(baseUrl: String): Result<String> {
        return runCatching {
            val emptyBody = "{}".toRequestBody(JSON_MEDIA_TYPE)
            val req = Request.Builder()
                .url("$baseUrl/api/elevenlabs/signed-url")
                .post(emptyBody)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val serverMsg = runCatching { JSONObject(raw).optString("message") }.getOrDefault("")
                    throw IllegalStateException(
                        serverMsg.ifBlank { "ElevenLabs live session unavailable (${resp.code})." }
                    )
                }
                val signedUrl = JSONObject(raw).optString("signedUrl", "").trim()
                if (!signedUrl.startsWith("wss://api.elevenlabs.io/")) {
                    throw IllegalStateException("Server returned an invalid ElevenLabs WebSocket URL.")
                }
                signedUrl
            }
        }
    }

    private fun openConversationalWebSocket(
        scope: CoroutineScope,
        signedUrl: String,
        languageCode: String,
        voiceGender: VoiceGender,
        systemPrompt: String,
        onError: (String) -> Unit
    ) {
        if (!initAudioOutput(16000)) {
            _isConnecting.value = false
            onError("Audio output could not initialize for ElevenLabs Live Voice.")
            return
        }

        val request = Request.Builder().url(signedUrl).build()
        webSocket = wsClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val initPayload = JSONObject().apply {
                    put("type", "conversation_initiation_client_data")
                    put(
                        "conversation_config_override",
                        JSONObject().put(
                            "agent",
                            JSONObject().apply {
                                put("language", languageCode)
                                if (systemPrompt.isNotBlank()) {
                                    put("prompt", JSONObject().put("prompt", systemPrompt.take(4000)))
                                }
                            }
                        )
                    )
                    put(
                        "dynamic_variables",
                        JSONObject().apply {
                            put("user_name", "Boss")
                            put("preferred_language", languageCode)
                            put("voice_gender", voiceGender.key)
                        }
                    )
                }
                ws.send(initPayload.toString())
                _isConnecting.value = false
                _isConnected.value = true
                _liveUserText.value = ""
                _liveAiText.value = ""
                startMicCapture(scope, ws, onError)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                runCatching {
                    val obj = JSONObject(text)
                    when (obj.optString("type")) {
                        "conversation_initiation_metadata" -> {
                            val meta = obj.optJSONObject("conversation_initiation_metadata_event")
                            val format = meta?.optString("agent_output_audio_format", "pcm_16000").orEmpty()
                            val sampleRate = parsePcmSampleRate(format)
                            if (sampleRate != currentOutputSampleRate) {
                                initAudioOutput(sampleRate)
                            }
                        }

                        "ping" -> {
                            val eventId = obj.optJSONObject("ping_event")?.opt("event_id")
                            if (eventId != null) {
                                val pong = JSONObject()
                                    .put("type", "pong")
                                    .put("event_id", eventId)
                                ws.send(pong.toString())
                            }
                        }

                        "interruption" -> {
                            flushAudioOutput()
                            _aiSpeaking.value = false
                        }

                        "user_transcript" -> {
                            val t = obj.optJSONObject("user_transcription_event")
                                ?.optString("user_transcript")
                                .orEmpty()
                            if (t.isNotBlank()) {
                                _liveUserText.value = t
                            }
                        }

                        "agent_response" -> {
                            val t = obj.optJSONObject("agent_response_event")
                                ?.optString("agent_response")
                                .orEmpty()
                            if (t.isNotBlank()) {
                                _liveAiText.value = t
                            }
                        }

                        "audio" -> {
                            val b64 = obj.optJSONObject("audio_event")
                                ?.optString("audio_base_64")
                                .orEmpty()
                            if (b64.isNotBlank()) {
                                _aiSpeaking.value = true
                                val pcm = Base64.decode(b64, Base64.DEFAULT)
                                synchronized(audioLock) {
                                    runCatching {
                                        if (audioTrack?.playState == AudioTrack.PLAYSTATE_PLAYING) {
                                            audioTrack?.write(pcm, 0, pcm.size)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                _isConnecting.value = false
                _isConnected.value = false
                _aiSpeaking.value = false
                if (userStopped) return
                val msg = when (response?.code) {
                    401, 403 -> "ElevenLabs Live Voice authentication failed. Check server configuration."
                    429 -> "ElevenLabs Live Voice rate limit reached. Please retry shortly."
                    else -> sanitize(t.message ?: "ElevenLabs Live Voice connection failed.")
                }
                onError(msg)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                _isConnecting.value = false
                _isConnected.value = false
                _aiSpeaking.value = false
                if (!userStopped && code != 1000) {
                    onError("ElevenLabs Live Voice closed: ${sanitize(reason.ifBlank { "code $code" })}")
                }
            }
        })
    }

    /**
     * Sends a text chat message into an active ElevenLabs Conversational AI session.
     */
    fun sendUserMessage(text: String) {
        val ws = webSocket ?: return
        if (!_isConnected.value || text.isBlank()) return
        val payload = JSONObject()
            .put("type", "user_message")
            .put("text", text.trim())
        runCatching { ws.send(payload.toString()) }
    }

    /**
     * Streams natural, human-like ElevenLabs speech (Hindi, Urdu, English) for replies
     * generated by the existing Gemini chat system. Returns true if ElevenLabs playback
     * started successfully, or false so the caller seamlessly falls back to Android TTS.
     */
    suspend fun speakViaElevenLabs(
        text: String,
        voiceGender: VoiceGender,
        languagePreference: String,
        onFinished: () -> Unit = {}
    ): Boolean {
        val base = getProxyBaseUrl()
        if (base.isEmpty() || text.isBlank()) return false

        val status = checkStatus()
        if (!status.configured) return false

        val audioBytes = withContext(Dispatchers.IO) {
            runCatching {
                val payload = JSONObject()
                    .put("text", text.take(4000))
                    .put("gender", voiceGender.key)
                    .put("language", toElevenLabsLanguageCode(languagePreference, text))
                val req = Request.Builder()
                    .url("$base/api/elevenlabs/tts")
                    .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bytes = resp.body?.bytes()
                    if (bytes != null && bytes.isNotEmpty()) bytes else null
                }
            }.getOrNull()
        } ?: return false

        val tempFile = withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(context.cacheDir, "elevenlabs_tts")
                if (!dir.exists()) dir.mkdirs()
                File(dir, "el_${System.currentTimeMillis()}.mp3").also { it.writeBytes(audioBytes) }
            }.getOrNull()
        } ?: return false

        return withContext(Dispatchers.Main) {
            stopTtsPlayback()
            runCatching {
                activeTempAudioFile = tempFile
                val player = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(tempFile.absolutePath)
                    setOnCompletionListener {
                        _aiSpeaking.value = false
                        stopTtsPlayback()
                        onFinished()
                    }
                    setOnErrorListener { _, _, _ ->
                        _aiSpeaking.value = false
                        stopTtsPlayback()
                        onFinished()
                        true
                    }
                    prepare()
                    start()
                }
                mediaPlayer = player
                _aiSpeaking.value = true
                true
            }.getOrElse {
                runCatching { tempFile.delete() }
                activeTempAudioFile = null
                _aiSpeaking.value = false
                false
            }
        }
    }

    private fun parsePcmSampleRate(format: String): Int {
        return when {
            format.contains("44100") -> 44100
            format.contains("24000") -> 24000
            format.contains("22050") -> 22050
            format.contains("8000") -> 8000
            else -> 16000
        }
    }

    private fun initAudioOutput(sampleRate: Int): Boolean {
        return runCatching {
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return false
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                return false
            }
            synchronized(audioLock) {
                runCatching { audioTrack?.stop(); audioTrack?.release() }
                audioTrack = track
                currentOutputSampleRate = sampleRate
                audioTrack?.play()
            }
            true
        }.getOrDefault(false)
    }

    private fun flushAudioOutput() {
        synchronized(audioLock) {
            runCatching {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.play()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMicCapture(scope: CoroutineScope, ws: WebSocket, onError: (String) -> Unit) {
        val minBuf = AudioRecord.getMinBufferSize(
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            onError("Microphone buffer error on this device.")
            return
        }
        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        }.getOrNull()

        if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder?.release() }
            onError("Microphone permission missing or mic is busy. Grant Microphone access in App Settings.")
            stopSession()
            return
        }

        audioRecord = recorder
        val started = runCatching { audioRecord?.startRecording() }.isSuccess
        if (!started) {
            onError("Could not start microphone recording for ElevenLabs Live Voice.")
            stopSession()
            return
        }

        recordJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(2048)
            while (isActive && _isConnected.value) {
                val read = runCatching { audioRecord?.read(buf, 0, buf.size) ?: -1 }.getOrDefault(-1)
                if (read > 0) {
                    val b64 = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP)
                    val payload = JSONObject().put("user_audio_chunk", b64)
                    if (!ws.send(payload.toString())) break
                }
            }
        }
    }

    fun toElevenLabsLanguageCode(languagePreference: String, sampleText: String = ""): String {
        if (sampleText.isNotBlank()) {
            if (Regex("[\\u0900-\\u097F]").containsMatchIn(sampleText)) return "hi"
            if (Regex("[\\u0600-\\u06FF]").containsMatchIn(sampleText)) return "ur"
            val hasHinglish = Regex(
                "\\b(haan|nahi|kya|kaise|karo|karungi|karunga|bataungi|bataunga|rahi|raha|dungi|dunga|karti|karta|hoon|hai|aap|aapka|aapke|mera|theek|bilkul|abhi|chalo|accha|samajh|karna|chahiye|ji|boss|zaroor|shukriya|meherbani)\\b",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(sampleText)
            if (hasHinglish) return "hi"
        }
        return when (languagePreference.trim().lowercase()) {
            "hindi", "hinglish", "hi" -> "hi"
            "urdu", "ur" -> "ur"
            else -> "en"
        }
    }

    fun stopTtsPlayback() {
        mainHandler.post {
            runCatching {
                mediaPlayer?.stop()
                mediaPlayer?.release()
            }
            mediaPlayer = null
            runCatching { activeTempAudioFile?.delete() }
            activeTempAudioFile = null
            if (!_isConnected.value) {
                _aiSpeaking.value = false
            }
        }
    }

    private fun cleanupLiveTransportOnly() {
        recordJob?.cancel()
        recordJob = null
        runCatching { audioRecord?.stop(); audioRecord?.release() }
        audioRecord = null
        synchronized(audioLock) {
            runCatching { audioTrack?.stop(); audioTrack?.release() }
            audioTrack = null
        }
        runCatching { webSocket?.close(1000, "Session ended") }
        webSocket = null
        _isConnected.value = false
        _aiSpeaking.value = false
    }

    fun stopSession() {
        userStopped = true
        _isConnecting.value = false
        cleanupLiveTransportOnly()
        stopTtsPlayback()
    }

    private fun sanitize(msg: String): String {
        return msg
            .replace(Regex("sk_[A-Za-z0-9_-]{10,}"), "[REDACTED]")
            .replace(Regex("conversation_signature=[^&\\s]+"), "conversation_signature=[REDACTED]")
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
