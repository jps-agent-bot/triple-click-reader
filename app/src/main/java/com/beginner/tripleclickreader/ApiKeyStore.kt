package com.beginner.tripleclickreader

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object ApiKeyStore {

    const val PREFS_NAME = "triple_click_prefs"
    const val KEY_SPEECH_RATE = "speech_rate"
    const val KEY_SHOW_FLOATING = "show_floating_button"
    const val KEY_VOICE_NAME = "selected_voice_name"
    private const val KEY_ENC_AI_API = "enc_gemini_api_key_v1"
    private const val KEYSTORE_ALIAS = "reader_gemini_aes_key_v1"

    enum class Provider {
        NONE,
        OPENAI,
        GEMINI
    }

    data class VoicePreset(
        val id: String,
        val label: String,
        val openAiVoice: String,
        val geminiVoice: String
    )

    val VOICE_PRESETS: List<VoicePreset> = listOf(
        VoicePreset("MALE_CALM", "Male 1 - Calm & Clear (Ash / Charon)", "ash", "Charon"),
        VoicePreset("MALE_DEEP", "Male 2 - Deep & Smooth (Onyx / Orus)", "onyx", "Orus"),
        VoicePreset("MALE_NATURAL", "Male 3 - Natural Conversational (Echo / Puck)", "echo", "Puck"),
        VoicePreset("MALE_WARM", "Male 4 - Warm Briefing (Ballad / Iapetus)", "ballad", "Iapetus"),
        VoicePreset("MALE_STEADY", "Male 5 - Steady Narrator (Fable / Schedar)", "fable", "Schedar"),
        VoicePreset("OFFLINE", "Phone Built-In Voice (Offline Only)", "", "")
    )

    val SPEED_PRESETS = floatArrayOf(1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getSpeechRate(context: Context): Float =
        prefs(context).getFloat(KEY_SPEECH_RATE, 1.0f).coerceIn(0.6f, 2.25f)

    fun setSpeechRate(context: Context, rate: Float) {
        prefs(context).edit().putFloat(KEY_SPEECH_RATE, rate.coerceIn(0.6f, 2.25f)).apply()
    }

    fun nextSpeedPreset(current: Float): Float {
        for (preset in SPEED_PRESETS) {
            if (preset > current + 0.04f) return preset
        }
        return SPEED_PRESETS.first()
    }

    fun getVoicePreset(context: Context): VoicePreset {
        val saved = prefs(context).getString(KEY_VOICE_NAME, "MALE_DEEP") ?: "MALE_DEEP"
        return VOICE_PRESETS.firstOrNull {
            it.id == saved || it.geminiVoice.equals(saved, ignoreCase = true) || it.openAiVoice.equals(saved, ignoreCase = true)
        } ?: VOICE_PRESETS[1] // Default to Deep & Smooth Male (Onyx / Orus)
    }

    fun setVoicePresetId(context: Context, presetId: String) {
        prefs(context).edit().putString(KEY_VOICE_NAME, presetId).apply()
    }

    fun isFloatingEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SHOW_FLOATING, true)

    fun setFloatingEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHOW_FLOATING, enabled).apply()
    }

    fun detectProvider(apiKey: String): Provider {
        val k = apiKey.trim()
        return when {
            k.isEmpty() -> Provider.NONE
            k.startsWith("sk-") -> Provider.OPENAI
            else -> Provider.GEMINI
        }
    }

    fun getActiveProvider(context: Context): Provider = detectProvider(getApiKey(context))

    fun hasApiKey(context: Context): Boolean = getApiKey(context).isNotBlank()

    fun saveApiKey(context: Context, rawKey: String) {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            prefs(context).edit().remove(KEY_ENC_AI_API).apply()
            return
        }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            val ctBytes = cipher.doFinal(trimmed.toByteArray(StandardCharsets.UTF_8))
            val ctB64 = Base64.encodeToString(ctBytes, Base64.NO_WRAP)
            prefs(context).edit().putString(KEY_ENC_AI_API, "$ivB64:$ctB64").apply()
        } catch (_: Exception) {
            prefs(context).edit().remove(KEY_ENC_AI_API).apply()
        }
    }

    fun getApiKey(context: Context): String {
        val stored = prefs(context).getString(KEY_ENC_AI_API, null) ?: return ""
        val parts = stored.split(':')
        if (parts.size != 2) return ""
        return try {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = keyStore.getKey(KEYSTORE_ALIAS, null) as? SecretKey ?: return ""
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), StandardCharsets.UTF_8).trim()
        } catch (_: Exception) {
            prefs(context).edit().remove(KEY_ENC_AI_API).apply()
            ""
        }
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keyStore.getKey(KEYSTORE_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }
}
