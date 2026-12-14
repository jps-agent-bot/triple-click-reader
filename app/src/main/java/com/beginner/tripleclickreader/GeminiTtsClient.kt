package com.beginner.tripleclickreader

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

object GeminiTtsClient {

    private const val GEMINI_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/interactions"
    private const val GEMINI_MODEL_ID = "gemini-3.8-flash-lite-tts"

    private const val OPENAI_ENDPOINT = "https://api.openai.com/v1/audio/speech"
    private const val OPENAI_PRIMARY_MODEL = "gpt-4o-mini-tts"
    private const val OPENAI_FALLBACK_MODEL = "tts-1"

    const val SAMPLE_RATE_HZ = 24000

    private const val CONNECT_TIMEOUT_MS = 6500
    private const val READ_TIMEOUT_MS = 12000

    class TtsException(message: String, val httpCode: Int = -1) : Exception(message)

    /**
     * Auto-routes to OpenAI (`sk-...`) or Gemini (`AIza...`), streaming 24 kHz 16-bit signed little-endian
     * mono PCM chunks immediately as bytes arrive over the network. Retries once on transient mobile network blips.
     */
    fun streamSpeechPcm(
        apiKey: String,
        text: String,
        preset: ApiKeyStore.VoicePreset,
        cancelFlag: AtomicBoolean,
        onPcmBytes: (ByteArray) -> Unit
    ) {
        val cleanText = TextCleaner.sanitizeForSpeech(text)
        if (cleanText.isBlank()) return

        var emittedAny = false
        val wrappedSink: (ByteArray) -> Unit = { bytes ->
            emittedAny = true
            onPcmBytes(bytes)
        }

        try {
            dispatchProviderStream(apiKey, cleanText, preset, cancelFlag, wrappedSink)
        } catch (e: Exception) {
            val isAuthError = e is TtsException && (e.httpCode == 401 || e.httpCode == 403)
            if (!cancelFlag.get() && !emittedAny && !isAuthError) {
                try {
                    Thread.sleep(350)
                } catch (_: InterruptedException) {
                    throw e
                }
                dispatchProviderStream(apiKey, cleanText, preset, cancelFlag, wrappedSink)
            } else {
                throw e
            }
        }
    }

    private fun dispatchProviderStream(
        apiKey: String,
        cleanText: String,
        preset: ApiKeyStore.VoicePreset,
        cancelFlag: AtomicBoolean,
        onPcmBytes: (ByteArray) -> Unit
    ) {
        when (ApiKeyStore.detectProvider(apiKey)) {
            ApiKeyStore.Provider.OPENAI -> streamOpenAiPcm(apiKey, cleanText, preset.openAiVoice.ifBlank { "onyx" }, cancelFlag, onPcmBytes)
            ApiKeyStore.Provider.GEMINI -> streamGeminiPcm(apiKey, cleanText, preset.geminiVoice.ifBlank { "Orus" }, cancelFlag, onPcmBytes)
            ApiKeyStore.Provider.NONE -> throw TtsException("No API key configured", 401)
        }
    }

    fun prefetchSpeechPcm(
        apiKey: String,
        text: String,
        preset: ApiKeyStore.VoicePreset,
        cancelFlag: AtomicBoolean
    ): ByteArray {
        val out = ByteArrayOutputStream(96 * 1024)
        streamSpeechPcm(apiKey, text, preset, cancelFlag) { bytes ->
            out.write(bytes)
        }
        return out.toByteArray()
    }

    private fun streamOpenAiPcm(
        apiKey: String,
        cleanText: String,
        openAiVoice: String,
        cancelFlag: AtomicBoolean,
        onPcmBytes: (ByteArray) -> Unit
    ) {
        try {
            streamOpenAiWithModel(
                apiKey = apiKey,
                model = OPENAI_PRIMARY_MODEL,
                cleanText = cleanText,
                voice = openAiVoice,
                includeInstructions = true,
                cancelFlag = cancelFlag,
                onPcmBytes = onPcmBytes
            )
        } catch (e: TtsException) {
            // If project restricts gpt-4o-mini-tts or voice ballad on legacy tts-1, retry seamlessly with tts-1
            if (!cancelFlag.get() && (e.httpCode == 400 || e.httpCode == 403 || e.httpCode == 404)) {
                val safeVoice = if (openAiVoice in listOf("onyx", "echo", "fable", "alloy", "nova", "shimmer", "ash")) {
                    openAiVoice
                } else {
                    "onyx"
                }
                streamOpenAiWithModel(
                    apiKey = apiKey,
                    model = OPENAI_FALLBACK_MODEL,
                    cleanText = cleanText,
                    voice = safeVoice,
                    includeInstructions = false,
                    cancelFlag = cancelFlag,
                    onPcmBytes = onPcmBytes
                )
            } else {
                throw e
            }
        }
    }

    private fun streamOpenAiWithModel(
        apiKey: String,
        model: String,
        cleanText: String,
        voice: String,
        includeInstructions: Boolean,
        cancelFlag: AtomicBoolean,
        onPcmBytes: (ByteArray) -> Unit
    ) {
        val bodyObj = JSONObject()
            .put("model", model)
            .put("input", cleanText)
            .put("voice", voice)
            .put("response_format", "pcm")
        if (includeInstructions) {
            bodyObj.put("instructions", "Speak naturally like a clear, conversational human male briefing.")
        }

        val conn = (URL(OPENAI_ENDPOINT).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            doInput = true
            useCaches = false
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }

        try {
            conn.outputStream.use { out ->
                out.write(bodyObj.toString().toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                throw TtsException("OpenAI voice HTTP $code", code)
            }

            var carryByte: Byte? = null
            var emittedAny = false
            val readBuf = ByteArray(4096)

            conn.inputStream.use { ins ->
                while (!cancelFlag.get()) {
                    val n = ins.read(readBuf)
                    if (n < 0) break
                    if (n == 0) continue

                    val slice = readBuf.copyOf(n)
                    val combined = if (carryByte != null) {
                        ByteArray(slice.size + 1).also {
                            it[0] = carryByte!!
                            System.arraycopy(slice, 0, it, 1, slice.size)
                        }
                    } else {
                        slice
                    }

                    val alignedLen = combined.size and 1.inv()
                    carryByte = if (combined.size % 2 != 0) combined[combined.size - 1] else null

                    if (alignedLen > 0) {
                        val aligned = if (alignedLen == combined.size) combined else combined.copyOf(alignedLen)
                        emittedAny = true
                        onPcmBytes(aligned)
                    }
                }
            }

            if (!emittedAny && !cancelFlag.get()) {
                throw TtsException("Empty audio response from OpenAI")
            }
        } finally {
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun streamGeminiPcm(
        apiKey: String,
        cleanText: String,
        voiceName: String,
        cancelFlag: AtomicBoolean,
        onPcmBytes: (ByteArray) -> Unit
    ) {
        val payload = buildGeminiPayload(cleanText, voiceName, stream = true)
        val conn = (URL(GEMINI_ENDPOINT).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            doInput = true
            useCaches = false
            setRequestProperty("x-goog-api-key", apiKey)
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "text/event-stream")
        }

        try {
            conn.outputStream.use { out ->
                out.write(payload.toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                throw TtsException("Gemini voice HTTP $code", code)
            }

            var carryByte: Byte? = null
            var emittedAny = false

            fun emitAligned(raw: ByteArray) {
                if (raw.isEmpty() || cancelFlag.get()) return
                val combined: ByteArray = if (carryByte != null) {
                    ByteArray(raw.size + 1).also {
                        it[0] = carryByte!!
                        System.arraycopy(raw, 0, it, 1, raw.size)
                    }
                } else {
                    raw
                }

                val alignedLen = combined.size and 1.inv()
                carryByte = if (combined.size % 2 != 0) combined[combined.size - 1] else null

                if (alignedLen > 0) {
                    val aligned = if (alignedLen == combined.size) combined else combined.copyOf(alignedLen)
                    emittedAny = true
                    onPcmBytes(aligned)
                }
            }

            BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8), 8192).use { reader ->
                val dataBuffer = StringBuilder()
                while (!cancelFlag.get()) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.startsWith("data:")) {
                        val jsonPart = trimmed.removePrefix("data:").trim()
                        if (jsonPart.isNotEmpty() && jsonPart != "[DONE]") {
                            val extracted = tryExtractGeminiAudioBase64(jsonPart)
                            if (extracted != null) {
                                dataBuffer.clear()
                                val decoded = Base64.decode(extracted, Base64.DEFAULT)
                                emitAligned(decoded)
                            } else if (!jsonPart.startsWith("{") || !jsonPart.endsWith("}")) {
                                dataBuffer.append(jsonPart)
                            }
                        }
                    } else if (trimmed.isEmpty() && dataBuffer.isNotEmpty()) {
                        val extracted = tryExtractGeminiAudioBase64(dataBuffer.toString())
                        dataBuffer.clear()
                        if (extracted != null) {
                            val decoded = Base64.decode(extracted, Base64.DEFAULT)
                            emitAligned(decoded)
                        }
                    } else if (trimmed.startsWith("{") && !emittedAny) {
                        val extracted = tryExtractGeminiAudioBase64(trimmed)
                        if (extracted != null) {
                            val decoded = Base64.decode(extracted, Base64.DEFAULT)
                            emitAligned(stripWavHeaderIfPresent(decoded))
                        }
                    }
                }
            }

            if (!emittedAny && !cancelFlag.get()) {
                throw TtsException("Empty audio response from Gemini")
            }
        } finally {
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun buildGeminiPayload(text: String, voiceName: String, stream: Boolean): String {
        val textItem = JSONObject()
            .put("type", "text")
            .put("text", text)
            .put(
                "annotations",
                JSONArray().put(
                    JSONObject()
                        .put("type", "speech_metadata")
                        .put("style", "clear, natural, conversational briefing")
                )
            )

        val userInput = JSONObject()
            .put("type", "user_input")
            .put("content", JSONArray().put(textItem))

        val responseFormat = JSONObject()
            .put("type", "audio")
            .put("mime_type", "audio/l16")
            .put("sample_rate", SAMPLE_RATE_HZ)

        val speechConfig = JSONArray().put(
            JSONObject().put("voice", voiceName)
        )

        val generationConfig = JSONObject()
            .put("speech_config", speechConfig)

        return JSONObject()
            .put("model", GEMINI_MODEL_ID)
            .put("store", false)
            .put("stream", stream)
            .put("input", JSONArray().put(userInput))
            .put("response_format", responseFormat)
            .put("generation_config", generationConfig)
            .toString()
    }

    private fun tryExtractGeminiAudioBase64(jsonStr: String): String? {
        return try {
            val obj = JSONObject(jsonStr)
            val delta = obj.optJSONObject("delta")
            if (delta != null) {
                val direct = delta.optString("data", "")
                if (direct.isNotEmpty()) return direct
                val nested = delta.optJSONObject("content")?.optString("data", "").orEmpty()
                if (nested.isNotEmpty()) return nested
            }
            val outputAudio = obj.optJSONObject("output_audio")?.optString("data", "").orEmpty()
            if (outputAudio.isNotEmpty()) return outputAudio
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun stripWavHeaderIfPresent(bytes: ByteArray): ByteArray {
        if (bytes.size > 44 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()
        ) {
            return bytes.copyOfRange(44, bytes.size - ((bytes.size - 44) % 2))
        }
        return bytes
    }
}
