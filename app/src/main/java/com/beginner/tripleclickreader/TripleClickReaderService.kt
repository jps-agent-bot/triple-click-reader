package com.beginner.tripleclickreader

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale
import java.util.UUID

class TripleClickReaderService : AccessibilityService(), TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val handler = Handler(Looper.getMainLooper())
    private val tapTimestamps = ArrayDeque<Long>()

    private var isReading = false
    private var currentQueue: List<String> = emptyList()
    private var currentIndex = 0
    private val recentlySpoken = LinkedHashSet<String>()

    companion object {
        private const val TRIPLE_TAP_WINDOW_MS = 750L
        private const val SCROLL_SETTLE_DELAY_MS = 700L
        private const val MAX_RECENT_MEMORY = 60
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.getDefault()
            tts?.setSpeechRate(1.0f)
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
                if (isReading) {
                    stopReading()
                } else {
                    startReadingCurrentScreen()
                }
            }
        }
    }

    override fun onInterrupt() {
        stopReading()
    }

    override fun onDestroy() {
        stopReading()
        tts?.shutdown()
        super.onDestroy()
    }

    // 2. Collect visible text from the active app and start speaking
    private fun startReadingCurrentScreen() {
        if (!ttsReady) return
        recentlySpoken.clear()
        val chunks = extractScreenText()
        if (chunks.isEmpty()) return

        isReading = true
        currentQueue = chunks
        currentIndex = 0
        speakCurrentChunk()
    }

    private fun speakCurrentChunk() {
        if (!isReading || currentIndex >= currentQueue.size) return
        val text = currentQueue[currentIndex]
        rememberSpoken(text)
        val utteranceId = UUID.randomUUID().toString()
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    private fun stopReading() {
        isReading = false
        handler.removeCallbacksAndMessages(null)
        tts?.stop()
        currentQueue = emptyList()
        currentIndex = 0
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
                // Reached the end of the scrollable page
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
}
