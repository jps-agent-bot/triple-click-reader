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

    private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/interactions"
    private const val MODEL_ID = "gemini-3.8-flash-lite-tts"
    const val SAMPLE_RATE_HZ = 24000

    private const val CONNECT_TIMEOUT_MS = 4500
    private const val READ_TIMEOUT_MS = 8500

    class TtsException(message: String, val httpCode: Int = -1) : Exception(message)

    /**
     * Streams 24 kHz 16-bit signed little-endian mono PCM chunks via SSE (`stream: true`, `store: false`).
     * Ensures every emitted ByteArray has an even byte count (2-byte PCM sample alignment).
     */
    fun streamSpeechPcm(
        apiKey: String,
        text: String,
        voiceName: String,
        cancelFlag: AtomicBoolean,
        onPcmBytes: (ByteArray) -> Unit
    ) {
        val cleanText = TextCleaner.sanitizeForSpeech(text)
        if (cleanText.isBlank()) return

        val payload = buildRequestPayload(cleanText, voiceName, stream = true)
        val conn = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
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
                throw TtsException("Cloud voice HTTP $code", code)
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
                    val aligned = if (alignedLen == combined.size) {
                        combined
                    } else {
                        combined.copyOf(alignedLen)
                    }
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
                            // Try immediate parse; if multi-line SSE data, accumulate until blank line
                            val extracted = tryExtractAudioBase64(jsonPart)
                            if (extracted != null) {
                                dataBuffer.clear()
                                val decoded = Base64.decode(extracted, Base64.DEFAULT)
                                emitAligned(decoded)
                            } else if (!jsonPart.startsWith("{") || !jsonPart.endsWith("}")) {
                                dataBuffer.append(jsonPart)
                            }
                        }
                    } else if (trimmed.isEmpty() && dataBuffer.isNotEmpty()) {
                        val extracted = tryExtractAudioBase64(dataBuffer.toString())
                        dataBuffer.clear()
                        if (extracted != null) {
                            val decoded = Base64.decode(extracted, Base64.DEFAULT)
                            emitAligned(decoded)
                        }
                    } else if (trimmed.startsWith("{") && !emittedAny) {
                        // Fallback if endpoint returned a single unary JSON object
                        val extracted = tryExtractAudioBase64(trimmed)
                        if (extracted != null) {
                            val decoded = Base64.decode(extracted, Base64.DEFAULT)
                            emitAligned(stripWavHeaderIfPresent(decoded))
                        }
                    }
                }
            }

            if (!emittedAny && !cancelFlag.get()) {
                throw TtsException("Empty audio response from cloud voice")
            }
        } finally {
            try {
                conn.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Prefetches a full chunk of 24 kHz 16-bit mono PCM into memory for zero-gap transition to the next chunk.
     */
    fun prefetchSpeechPcm(
        apiKey: String,
        text: String,
        voiceName: String,
        cancelFlag: AtomicBoolean
    ): ByteArray {
        val out = ByteArrayOutputStream(96 * 1024)
        streamSpeechPcm(apiKey, text, voiceName, cancelFlag) { bytes ->
            out.write(bytes)
        }
        return out.toByteArray()
    }

    private fun buildRequestPayload(text: String, voiceName: String, stream: Boolean): String {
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
            .put("model", MODEL_ID)
            .put("store", false) // Never retain user private business docs for 55 days
            .put("stream", stream)
            .put("input", JSONArray().put(userInput))
            .put("response_format", responseFormat)
            .put("generation_config", generationConfig)
            .toString()
    }

    private fun tryExtractAudioBase64(jsonStr: String): String? {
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
