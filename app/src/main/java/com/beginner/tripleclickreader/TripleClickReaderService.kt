package com.beginner.tripleclickreader

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

class TripleClickReaderService : AccessibilityService(), TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val handler = Handler(Looper.getMainLooper())
    private val tapTimestamps = ArrayDeque<Long>()

    private var isReading = false
    private var currentQueue: List<String> = emptyList()
    private var currentIndex = 0
    private val recentlySpoken = LinkedHashSet<String>()

    private var windowManager: WindowManager? = null
    private var floatingButton: TextView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var prefs: SharedPreferences? = null

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == MainActivity.KEY_SHOW_FLOATING) {
            handler.post { syncFloatingButtonVisibility() }
        }
    }

    companion object {
        private const val TRIPLE_TAP_WINDOW_MS = 750L
        private const val SCROLL_SETTLE_DELAY_MS = 700L
        private const val MAX_RECENT_MEMORY = 60
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        tts = TextToSpeech(this, this)
        prefs = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        prefs?.registerOnSharedPreferenceChangeListener(prefListener)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        syncFloatingButtonVisibility()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.getDefault()
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}

                override fun onDone(utteranceId: String?) {
                    handler.post {
                        if (!isReading) return@post
                        currentIndex += 1
                        if (currentIndex < currentQueue.size) {
                            speakCurrentChunk()
                        } else {
                            autoScrollAndContinue()
                        }
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    handler.post { stopReading() }
                }
            })
            ttsReady = true
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        // 1. Triple-tap detector: 3 click events within 750ms toggles reading
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val now = System.currentTimeMillis()
            tapTimestamps.addLast(now)
            while (tapTimestamps.isNotEmpty() && now - tapTimestamps.first() > TRIPLE_TAP_WINDOW_MS) {
                tapTimestamps.removeFirst()
            }
            if (tapTimestamps.size >= 3) {
                tapTimestamps.clear()
                toggleReading()
            }
        }
    }

    override fun onInterrupt() {
        stopReading()
    }

    override fun onDestroy() {
        stopReading()
        removeFloatingButton()
        prefs?.unregisterOnSharedPreferenceChangeListener(prefListener)
        tts?.shutdown()
        super.onDestroy()
    }

    private fun toggleReading() {
        if (isReading) {
            stopReading()
        } else {
            startReadingCurrentScreen()
        }
    }

    // 2. Collect visible text from the active app and start speaking
    private fun startReadingCurrentScreen() {
        if (!ttsReady) return
        recentlySpoken.clear()
        val chunks = extractScreenText()
        if (chunks.isEmpty()) return

        isReading = true
        updateFloatingButtonAppearance()
        currentQueue = chunks
        currentIndex = 0
        speakCurrentChunk()
    }

    private fun speakCurrentChunk() {
        if (!isReading || currentIndex >= currentQueue.size) return
        val text = currentQueue[currentIndex]
        rememberSpoken(text)

        val rate = prefs?.getFloat(MainActivity.KEY_SPEECH_RATE, 1.0f)?.coerceIn(0.5f, 2.0f) ?: 1.0f
        tts?.setSpeechRate(rate)

        val utteranceId = UUID.randomUUID().toString()
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    private fun stopReading() {
        isReading = false
        handler.removeCallbacksAndMessages(null)
        tts?.stop()
        currentQueue = emptyList()
        currentIndex = 0
        updateFloatingButtonAppearance()
    }

    // 3. Auto-scroll down, wait for new text to load, and keep reading
    private fun autoScrollAndContinue() {
        if (!isReading) return
        val root = rootInActiveWindow
        val scrolledViaNode = root != null && tryScrollNode(root)
        if (!scrolledViaNode) {
            performSwipeUpGesture()
        }

        handler.postDelayed({
            if (!isReading) return@postDelayed
            val nextChunks = extractScreenText().filter { !recentlySpoken.contains(it) }
            if (nextChunks.isEmpty()) {
                stopReading()
            } else {
                currentQueue = nextChunks
                currentIndex = 0
                speakCurrentChunk()
            }
        }, SCROLL_SETTLE_DELAY_MS)
    }

    private fun extractScreenText(): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        val results = mutableListOf<String>()
        val seenOnScreen = HashSet<String>()

        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || !node.isVisibleToUser) return
            val raw = node.text?.toString()?.trim()
            if (!raw.isNullOrEmpty() && raw.length >= 2 && seenOnScreen.add(raw)) {
                results.add(raw)
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i))
            }
        }

        walk(root)
        return results
    }

    private fun tryScrollNode(node: AccessibilityNodeInfo): Boolean {
        if (node.isScrollable && node.isVisibleToUser) {
            if (node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                return true
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (tryScrollNode(child)) return true
        }
        return false
    }

    private fun performSwipeUpGesture() {
        val metrics = resources.displayMetrics
        val x = metrics.widthPixels * 0.5f
        val startY = metrics.heightPixels * 0.75f
        val endY = metrics.heightPixels * 0.25f

        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 350L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun rememberSpoken(text: String) {
        recentlySpoken.add(text)
        if (recentlySpoken.size > MAX_RECENT_MEMORY) {
            val iterator = recentlySpoken.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
    }

    // 4. Step 2: Draggable floating Read / Stop bubble (uses Accessibility Overlay — no extra permission)
    private fun syncFloatingButtonVisibility() {
        val shouldShow = prefs?.getBoolean(MainActivity.KEY_SHOW_FLOATING, true) ?: true
        if (shouldShow) {
            showFloatingButton()
        } else {
            removeFloatingButton()
        }
    }

    private fun showFloatingButton() {
        if (floatingButton != null) return
        val wm = windowManager ?: return

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 24
            y = 320
        }

        val btn = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(34, 22, 34, 22)
            elevation = 10f
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        btn.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    params.x = (initialX - dx).coerceAtLeast(0)
                    params.y = (initialY + dy).coerceAtLeast(0)
                    try {
                        wm.updateViewLayout(v, params)
                    } catch (_: Exception) {
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val movedX = abs(event.rawX - initialTouchX)
                    val movedY = abs(event.rawY - initialTouchY)
                    if (movedX < 18 && movedY < 18) {
                        v.performClick()
                        toggleReading()
                    }
                    true
                }
                else -> false
            }
        }

        floatingButton = btn
        overlayParams = params
        updateFloatingButtonAppearance()

        try {
            wm.addView(btn, params)
        } catch (_: Exception) {
            floatingButton = null
            overlayParams = null
        }
    }

    private fun updateFloatingButtonAppearance() {
        val btn = floatingButton ?: return
        val bg = GradientDrawable().apply {
            cornerRadius = 60f
            setColor(if (isReading) Color.parseColor("#E11D48") else Color.parseColor("#4F46E5"))
        }
        btn.background = bg
        btn.text = if (isReading) "■ Stop" else "▶ Read"
    }

    private fun removeFloatingButton() {
        val btn = floatingButton ?: return
        try {
            windowManager?.removeView(btn)
        } catch (_: Exception) {
        }
        floatingButton = null
        overlayParams = null
    }
}
