package com.beginner.tripleclickreader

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
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var statusView: TextView
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        tts = TextToSpeech(this, this)

        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }

        val title = TextView(this).apply {
            text = "Triple-Click Reader (Step 1)"
            textSize = 24f
            setTextColor(Color.parseColor("#111827"))
            setPadding(0, 0, 0, 16)
        }

        statusView = TextView(this).apply {
            textSize = 16f
            setPadding(28, 24, 28, 24)
            setBackgroundColor(Color.parseColor("#EEF2FF"))
            setTextColor(Color.parseColor("#312E81"))
        }

        val instructions = TextView(this).apply {
            text = "\nHow to turn it on:\n" +
                "1. Tap 'Open Accessibility Settings' below.\n" +
                "2. Tap 'Installed apps' (or 'Downloaded apps') -> 'Triple-Click Reader'.\n" +
                "3. Switch the service ON and allow permissions.\n" +
                "4. Open any app and triple-tap to start reading and auto-scrolling. Triple-tap again to stop.\n"
            textSize = 15f
            setTextColor(Color.parseColor("#374151"))
            setLineSpacing(6f, 1.15f)
        }

        val openSettingsBtn = Button(this).apply {
            text = "Open Accessibility Settings"
            isAllCaps = false
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val testVoiceBtn = Button(this).apply {
            text = "Test Voice"
            isAllCaps = false
            setOnClickListener {
                if (ttsReady) {
                    tts?.speak(
                        "Triple-Click Reader is ready. Turn on the accessibility service, then triple-tap inside any app.",
                        TextToSpeech.QUEUE_FLUSH,
                        null,
                        "test_voice"
                    )
                }
            }
        }

        val spacer = TextView(this).apply {
            height = 24
        }

        container.addView(title)
        container.addView(statusView)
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
            "Status: ON — Ready to triple-tap in any app"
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
