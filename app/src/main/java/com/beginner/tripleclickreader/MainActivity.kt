package com.beginner.tripleclickreader

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.text.TextUtils
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    companion object {
        const val PREFS_NAME = "triple_click_prefs"
        const val KEY_SPEECH_RATE = "speech_rate"
        const val KEY_SHOW_FLOATING = "show_floating_button"
    }

    private lateinit var statusView: TextView
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        tts = TextToSpeech(this, this)
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedRate = prefs.getFloat(KEY_SPEECH_RATE, 1.0f).coerceIn(0.5f, 2.0f)
        val savedFloating = prefs.getBoolean(KEY_SHOW_FLOATING, true)

        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }

        val title = TextView(this).apply {
            text = "Triple-Click Reader (Step 2)"
            textSize = 24f
            setTextColor(Color.parseColor("#111827"))
            setPadding(0, 0, 0, 16)
        }

        statusView = TextView(this).apply {
            textSize = 15f
            setPadding(28, 24, 28, 24)
            setBackgroundColor(Color.parseColor("#EEF2FF"))
            setTextColor(Color.parseColor("#312E81"))
        }

        // Step 2: Reading speed slider (0.5x to 2.0x in 0.1x steps)
        val speedLabel = TextView(this).apply {
            text = String.format(Locale.US, "Reading Speed: %.1fx", savedRate)
            textSize = 16f
            setTextColor(Color.parseColor("#111827"))
            setPadding(0, 36, 0, 8)
        }

        val speedSlider = SeekBar(this).apply {
            max = 15 // 0 -> 0.5x, 5 -> 1.0x, 15 -> 2.0x
            progress = ((savedRate - 0.5f) * 10f).toInt().coerceIn(0, 15)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val rate = 0.5f + (progress / 10f)
                    speedLabel.text = String.format(Locale.US, "Reading Speed: %.1fx", rate)
                    prefs.edit().putFloat(KEY_SPEECH_RATE, rate).apply()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }

        // Step 2: Toggle for the draggable floating Read/Stop button
        val floatingSwitch = SwitchCompat(this).apply {
            text = "Show floating Read / Stop button"
            textSize = 16f
            isChecked = savedFloating
            setPadding(0, 32, 0, 24)
            setOnCheckedChangeListener { _, isChecked ->
                prefs.edit().putBoolean(KEY_SHOW_FLOATING, isChecked).apply()
            }
        }

        val instructions = TextView(this).apply {
            text = "How to use:\n" +
                "1. Turn on Triple-Click Reader in Accessibility Settings.\n" +
                "2. Open any app and either triple-tap or tap the floating ▶ Read button.\n" +
                "3. Drag the floating button anywhere along the screen edge to move it.\n" +
                "4. Tap ■ Stop (or triple-tap again) anytime to pause.\n"
            textSize = 14f
            setTextColor(Color.parseColor("#374151"))
            setLineSpacing(6f, 1.15f)
            setPadding(0, 8, 0, 24)
        }

        val openSettingsBtn = Button(this).apply {
            text = "Open Accessibility Settings"
            isAllCaps = false
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val testVoiceBtn = Button(this).apply {
            text = "Test Voice at Current Speed"
            isAllCaps = false
            setOnClickListener {
                if (ttsReady) {
                    val rate = prefs.getFloat(KEY_SPEECH_RATE, 1.0f).coerceIn(0.5f, 2.0f)
                    tts?.setSpeechRate(rate)
                    tts?.speak(
                        "Triple-Click Reader is ready at this reading speed. Tap the floating button or triple-tap in any app to start.",
                        TextToSpeech.QUEUE_FLUSH,
                        null,
                        "test_voice"
                    )
                }
            }
        }

        val spacer = TextView(this).apply { height = 20 }

        container.addView(title)
        container.addView(statusView)
        container.addView(speedLabel)
        container.addView(speedSlider)
        container.addView(floatingSwitch)
        container.addView(instructions)
        container.addView(openSettingsBtn)
        container.addView(spacer)
        container.addView(testVoiceBtn)
        scroll.addView(container)
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        val enabled = isServiceEnabled()
        statusView.text = if (enabled) {
            "Status: ON — Ready in any app"
        } else {
            "Status: OFF — Enable Triple-Click Reader in Accessibility Settings"
        }
        statusView.gravity = Gravity.START
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.getDefault()
            ttsReady = true
        }
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun isServiceEnabled(): Boolean {
        val expected = "$packageName/${TripleClickReaderService::class.java.canonicalName}"
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            if (splitter.next().equals(expected, ignoreCase = true)) {
                return true
            }
        }
        return false
    }
}
