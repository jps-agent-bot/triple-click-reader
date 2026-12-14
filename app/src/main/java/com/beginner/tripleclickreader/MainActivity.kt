package com.beginner.tripleclickreader

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var nowPlayingTitle: TextView
    private lateinit var nowPlayingMeta: TextView
    private lateinit var nowPlayingPreview: TextView
    private lateinit var playPauseMainBtn: Button
    private lateinit var speedButtons: List<Pair<Float, TextView>>
    private lateinit var keyStatusText: TextView
    private lateinit var manualKeyBox: EditText
    private lateinit var manualKeyRow: LinearLayout
    private lateinit var accessibilityStatusText: TextView

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            readPickedUriImmediately(uri)
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val stateListener: (ReaderState.Snapshot) -> Unit = { snap ->
        renderPlaybackSnapshot(snap)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        buildUi()
        ReaderState.addListener(stateListener)
    }

    override fun onResume() {
        super.onResume()
        refreshKeyStatus()
        refreshAccessibilityStatus()
    }

    override fun onDestroy() {
        ReaderState.removeListener(stateListener)
        super.onDestroy()
    }

    private fun buildUi() {
        val bgColor = Color.parseColor("#F8FAFC")
        val cardColor = Color.WHITE
        val borderColor = Color.parseColor("#E2E8F0")
        val inkColor = Color.parseColor("#0F172A")
        val mutedColor = Color.parseColor("#475569")

        val scroll = ScrollView(this).apply {
            setBackgroundColor(bgColor)
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(32))
        }

        val headerTitle = TextView(this).apply {
            text = "Briefing Reader"
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(inkColor)
        }

        val headerSub = TextView(this).apply {
            text = "1-tap natural male voice for MD, PDF, HTML, TXT, paste, or highlight."
            textSize = 14f
            setTextColor(mutedColor)
            setPadding(0, dp(4), 0, dp(14))
        }

        // 1. Instant 1-Tap Actions Card (Paste & Read + Open File)
        val quickCard = makeCard(cardColor, borderColor)
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
        }

        val pasteReadBtn = makeActionButton(
            text = "📋 Paste & Read",
            bgHex = "#0F172A",
            textHex = "#FFFFFF"
        ) {
            pasteAndReadFromClipboard()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }

        val openFileBtn = makeActionButton(
            text = "📂 Open File",
            bgHex = "#2563EB",
            textHex = "#FFFFFF"
        ) {
            filePickerLauncher.launch(
                arrayOf(
                    "application/pdf",
                    "text/*",
                    "application/octet-stream",
                    "*/*"
                )
            )
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
            }
        }

        quickRow.addView(pasteReadBtn)
        quickRow.addView(openFileBtn)

        val quickHint = TextView(this).apply {
            text = "Zero-click shortcuts: Share any Drive/chat file to Briefing Reader, or highlight text in any app and tap ▶ Briefing (check the three-dot menu on the highlight bar)."
            textSize = 12.5f
            setTextColor(mutedColor)
            setPadding(0, dp(10), 0, 0)
        }

        quickCard.addView(quickRow)
        quickCard.addView(quickHint)

        // 2. Now Playing & Live Speed Card
        val playerCard = makeCard(cardColor, borderColor)

        nowPlayingTitle = TextView(this).apply {
            text = "Ready to Read"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(inkColor)
        }

        nowPlayingMeta = TextView(this).apply {
            text = "Idle"
            textSize = 13f
            setTextColor(Color.parseColor("#1D4ED8"))
            setPadding(0, dp(3), 0, dp(6))
        }

        nowPlayingPreview = TextView(this).apply {
            text = "Open a file, share from Google Drive, highlight text, or tap Paste & Read."
            textSize = 14f
            setTextColor(mutedColor)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, dp(12))
        }

        val transportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 4f
        }

        val prevBtn = makeActionButton("⏮ Back", "#F1F5F9", "#0F172A") {
            ReaderPlaybackService.sendControl(this, ReaderPlaybackService.ACTION_PREV)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            }
        }

        playPauseMainBtn = makeActionButton("▶ Play", "#16A34A", "#FFFFFF") {
            val snap = ReaderState.current
            if (snap.isActive) {
                ReaderPlaybackService.sendControl(this, ReaderPlaybackService.ACTION_TOGGLE_PAUSE)
            } else {
                pasteAndReadFromClipboard()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
        }

        val nextBtn = makeActionButton("Next ⏭", "#F1F5F9", "#0F172A") {
            ReaderPlaybackService.sendControl(this, ReaderPlaybackService.ACTION_NEXT)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
        }

        val stopBtn = makeActionButton("■", "#FEE2E2", "#991B1B") {
            ReaderPlaybackService.sendControl(this, ReaderPlaybackService.ACTION_STOP)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f).apply {
                marginStart = dp(4)
            }
        }

        transportRow.addView(prevBtn)
        transportRow.addView(playPauseMainBtn)
        transportRow.addView(nextBtn)
        transportRow.addView(stopBtn)

        val speedRowLabel = TextView(this).apply {
            text = "Speed (1 tap live)"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(inkColor)
            setPadding(0, dp(14), 0, dp(6))
        }

        val speedRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = ApiKeyStore.SPEED_PRESETS.size.toFloat()
        }

        val builtSpeedBtns = mutableListOf<Pair<Float, TextView>>()
        for (preset in ApiKeyStore.SPEED_PRESETS) {
            val pill = TextView(this).apply {
                text = if (preset == 1.0f || preset == 2.0f) {
                    String.format(Locale.US, "%.0fx", preset)
                } else if (preset == 1.5f) {
                    "1.5x"
                } else {
                    String.format(Locale.US, "%.2fx", preset)
                }
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(10))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                }
                setOnClickListener {
                    ApiKeyStore.setSpeechRate(this@MainActivity, preset)
                    ReaderPlaybackService.sendControl(
                        this@MainActivity,
                        ReaderPlaybackService.ACTION_SET_SPEED,
                        speed = preset
                    )
                    highlightActiveSpeed(preset)
                }
            }
            builtSpeedBtns.add(preset to pill)
            speedRow.addView(pill)
        }
        speedButtons = builtSpeedBtns
        highlightActiveSpeed(ApiKeyStore.getSpeechRate(this))

        playerCard.addView(nowPlayingTitle)
        playerCard.addView(nowPlayingMeta)
        playerCard.addView(nowPlayingPreview)
        playerCard.addView(transportRow)
        playerCard.addView(speedRowLabel)
        playerCard.addView(speedRow)

        // 3. Studio Male Voice & One-Time Gemini Key Card
        val voiceCard = makeCard(cardColor, borderColor)

        val voiceHeading = TextView(this).apply {
            text = "Human Male Voice"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(inkColor)
            setPadding(0, 0, 0, dp(6))
        }

        val voiceLabels = ApiKeyStore.VOICE_PRESETS.map { it.label }
        val voiceSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                voiceLabels
            )
            val savedPreset = ApiKeyStore.getVoicePreset(this@MainActivity)
            val idx = ApiKeyStore.VOICE_PRESETS.indexOfFirst { it.id == savedPreset.id }.coerceAtLeast(0)
            setSelection(idx)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    val chosen = ApiKeyStore.VOICE_PRESETS[pos].id
                    ApiKeyStore.setVoicePresetId(this@MainActivity, chosen)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }

        keyStatusText = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(10), 0, dp(8))
        }

        val keyButtonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val pasteKeyBtn = makeActionButton("Paste OpenAI / Gemini Key", "#0F172A", "#FFFFFF") {
            val clip = readClipboardText()?.trim().orEmpty()
            if (clip.length >= 20 && !clip.contains(' ') && !clip.contains('\n')) {
                ApiKeyStore.saveApiKey(this, clip)
                manualKeyRow.visibility = View.GONE
                refreshKeyStatus()
                val prov = if (clip.startsWith("sk-")) "OpenAI" else "Gemini"
                Toast.makeText(this, "$prov key saved on phone", Toast.LENGTH_SHORT).show()
            } else {
                manualKeyRow.visibility = View.VISIBLE
                manualKeyBox.requestFocus()
                Toast.makeText(this, "Copy your OpenAI or Gemini key first, or paste below", Toast.LENGTH_SHORT).show()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                marginEnd = dp(6)
            }
        }

        val testVoiceBtn = makeActionButton("Test Voice", "#E2E8F0", "#0F172A") {
            ReaderPlaybackService.startRawText(
                context = applicationContext,
                text = "Briefing Reader is ready. Share any markdown, HTML, or PDF file, highlight text, or tap Paste and Read.",
                title = "Voice Check"
            )
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.7f)
        }

        keyButtonsRow.addView(pasteKeyBtn)
        keyButtonsRow.addView(testVoiceBtn)

        manualKeyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }

        manualKeyBox = EditText(this).apply {
            hint = "Paste OpenAI (sk-...) or Gemini key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            textSize = 13.5f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }

        val saveManualBtn = makeActionButton("Save", "#16A34A", "#FFFFFF") {
            val entered = manualKeyBox.text?.toString()?.trim().orEmpty()
            ApiKeyStore.saveApiKey(this, entered)
            manualKeyBox.setText("")
            manualKeyRow.visibility = View.GONE
            refreshKeyStatus()
            Toast.makeText(this, if (entered.isNotEmpty()) "Key saved" else "Key cleared", Toast.LENGTH_SHORT).show()
        }

        manualKeyRow.addView(manualKeyBox)
        manualKeyRow.addView(saveManualBtn)

        voiceCard.addView(voiceHeading)
        voiceCard.addView(voiceSpinner)
        voiceCard.addView(keyStatusText)
        voiceCard.addView(keyButtonsRow)
        voiceCard.addView(manualKeyRow)

        // 4. Optional Floating Overlay / On-Screen Reader Card
        val overlayCard = makeCard(cardColor, borderColor)

        val floatingSwitch = SwitchCompat(this).apply {
            text = "Floating mini-player & screen Read pill"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(inkColor)
            isChecked = ApiKeyStore.isFloatingEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, isChecked ->
                ApiKeyStore.setFloatingEnabled(this@MainActivity, isChecked)
            }
        }

        accessibilityStatusText = TextView(this).apply {
            textSize = 12.5f
            setTextColor(mutedColor)
            setPadding(0, dp(6), 0, dp(8))
        }

        val accSettingsBtn = makeActionButton("Accessibility Settings (Optional)", "#F1F5F9", "#0F172A") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        overlayCard.addView(floatingSwitch)
        overlayCard.addView(accessibilityStatusText)
        overlayCard.addView(accSettingsBtn)

        root.addView(headerTitle)
        root.addView(headerSub)
        root.addView(quickCard)
        root.addView(playerCard)
        root.addView(voiceCard)
        root.addView(overlayCard)
        scroll.addView(root)
        setContentView(scroll)

        refreshKeyStatus()
        refreshAccessibilityStatus()
    }

    private fun pasteAndReadFromClipboard() {
        val text = readClipboardText()
        if (text.isNullOrBlank()) {
            Toast.makeText(this, "Clipboard is empty — copy text first", Toast.LENGTH_SHORT).show()
            return
        }
        ReaderPlaybackService.startRawText(
            context = applicationContext,
            text = text,
            title = "Pasted Text"
        )
    }

    private fun readClipboardText(): String? {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        val item = clip.getItemAt(0)
        val html = item.htmlText
        if (!html.isNullOrBlank() && TextCleaner.looksLikeHtml(html, "text/html", null)) {
            return html
        }
        return item.coerceToText(this)?.toString()
    }

    private fun readPickedUriImmediately(uri: Uri) {
        try {
            val (tempFile, displayName) = DocumentLoader.copyUriToTempCache(this, uri)
            val mime = contentResolver.getType(uri)
            ReaderPlaybackService.startTempFile(
                context = applicationContext,
                tempFile = tempFile,
                displayName = displayName,
                mimeType = mime
            )
        } catch (e: Exception) {
            Toast.makeText(
                this,
                e.message?.take(80) ?: "Could not open file",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun renderPlaybackSnapshot(snap: ReaderState.Snapshot) {
        nowPlayingTitle.text = snap.title
        val partStr = if (snap.totalChunks > 0) {
            String.format(Locale.US, "Part %d of %d • %s", snap.currentIndex + 1, snap.totalChunks, snap.voiceLabel)
        } else {
            snap.voiceLabel
        }
        nowPlayingMeta.text = when (snap.mode) {
            ReaderState.PlaybackMode.LOADING -> "Preparing • ${snap.statusNote.ifBlank { partStr }}"
            ReaderState.PlaybackMode.PLAYING -> if (snap.statusNote.isNotBlank()) "$partStr • ${snap.statusNote}" else "Playing • $partStr"
            ReaderState.PlaybackMode.PAUSED -> "Paused • $partStr"
            ReaderState.PlaybackMode.IDLE -> snap.statusNote.ifBlank { "Idle • Tap Paste & Read or Open File" }
        }

        if (snap.currentPreview.isNotBlank()) {
            nowPlayingPreview.text = snap.currentPreview
        } else if (!snap.isActive) {
            nowPlayingPreview.text = "Open a file, share from Google Drive, highlight text, or tap Paste & Read."
        }

        when (snap.mode) {
            ReaderState.PlaybackMode.PLAYING, ReaderState.PlaybackMode.LOADING -> {
                playPauseMainBtn.text = "⏸ Pause"
                styleButton(playPauseMainBtn, "#D97706", "#FFFFFF")
            }
            ReaderState.PlaybackMode.PAUSED -> {
                playPauseMainBtn.text = "▶ Resume"
                styleButton(playPauseMainBtn, "#16A34A", "#FFFFFF")
            }
            ReaderState.PlaybackMode.IDLE -> {
                playPauseMainBtn.text = "▶ Paste & Play"
                styleButton(playPauseMainBtn, "#16A34A", "#FFFFFF")
            }
        }

        highlightActiveSpeed(snap.speed)
    }

    private fun highlightActiveSpeed(activeRate: Float) {
        for ((preset, view) in speedButtons) {
            val selected = abs(preset - activeRate) < 0.04f
            view.background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(if (selected) Color.parseColor("#1D4ED8") else Color.parseColor("#F1F5F9"))
            }
            view.setTextColor(if (selected) Color.WHITE else Color.parseColor("#0F172A"))
        }
    }

    private fun refreshKeyStatus() {
        when (ApiKeyStore.getActiveProvider(this)) {
            ApiKeyStore.Provider.OPENAI -> {
                keyStatusText.text = "Studio AI Voice: OpenAI Active (key saved privately on device)"
                keyStatusText.setTextColor(Color.parseColor("#15803D"))
            }
            ApiKeyStore.Provider.GEMINI -> {
                keyStatusText.text = "Studio AI Voice: Gemini Active (key saved privately on device, 55-day storage off)"
                keyStatusText.setTextColor(Color.parseColor("#15803D"))
            }
            ApiKeyStore.Provider.NONE -> {
                keyStatusText.text = "Studio AI Voice: Paste your OpenAI (sk-...) or Gemini key once for realistic male voice"
                keyStatusText.setTextColor(Color.parseColor("#B45309"))
            }
        }
    }

    private fun refreshAccessibilityStatus() {
        val on = isServiceEnabled()
        accessibilityStatusText.text = if (on) {
            "Status: ON — Floating mini-player appears over any app while playing."
        } else {
            "Status: OFF — Sharing files, Paste & Read, and Highlight -> ▶ Briefing already work without this."
        }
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

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun makeCard(bgColor: Int, strokeColor: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(bgColor)
                setStroke(dp(1), strokeColor)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(12)
            }
        }
    }

    private fun makeActionButton(text: String, bgHex: String, textHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            styleButton(this, bgHex, textHex)
            setOnClickListener { onClick() }
        }
    }

    private fun styleButton(btn: Button, bgHex: String, textHex: String) {
        btn.backgroundTintList = null
        btn.background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(Color.parseColor(bgHex))
        }
        btn.setTextColor(Color.parseColor(textHex))
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
