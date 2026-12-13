package com.beginner.tripleclickreader

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs

class TripleClickReaderService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val tapTimestamps = ArrayDeque<Long>()
    private val recentlySpokenScreenParagraphs = LinkedHashSet<String>()

    private var windowManager: WindowManager? = null
    private var overlayRoot: LinearLayout? = null
    private var idleReadBtn: TextView? = null
    private var activeControlsRow: LinearLayout? = null
    private var prevBtn: TextView? = null
    private var playPauseBtn: TextView? = null
    private var nextBtn: TextView? = null
    private var speedBtn: TextView? = null
    private var closeBtn: TextView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var prefs: SharedPreferences? = null

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == ApiKeyStore.KEY_SHOW_FLOATING) {
            handler.post { syncFloatingButtonVisibility() }
        }
    }

    private val stateListener: (ReaderState.Snapshot) -> Unit = { snap ->
        updateFloatingBarForState(snap)
    }

    companion object {
        private const val TRIPLE_TAP_WINDOW_MS = 700L
        private const val SCROLL_SETTLE_DELAY_MS = 750L
        private const val MAX_RECENT_MEMORY = 80
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = ApiKeyStore.prefs(this)
        prefs?.registerOnSharedPreferenceChangeListener(prefListener)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        ReaderPlaybackService.onScreenQueueExhausted = {
            handler.post { autoScrollAndContinueScreenReading() }
        }

        syncFloatingButtonVisibility()
        ReaderState.addListener(stateListener)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        // Ignore clicks inside our own app or floating mini-player so fast speed/skip taps never misfire triple-tap
        val pkg = event.packageName?.toString()
        if (pkg == packageName) return

        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val now = System.currentTimeMillis()
            tapTimestamps.addLast(now)
            while (tapTimestamps.isNotEmpty() && now - tapTimestamps.first() > TRIPLE_TAP_WINDOW_MS) {
                tapTimestamps.removeFirst()
            }
            if (tapTimestamps.size >= 3) {
                tapTimestamps.clear()
                val snap = ReaderState.current
                if (snap.isActive) {
                    // Never overwrite active file/paste playback with screen scraping; toggle pause instead
                    ReaderPlaybackService.sendControl(this, ReaderPlaybackService.ACTION_TOGGLE_PAUSE)
                } else {
                    startReadingCleanScreen()
                }
            }
        }
    }

    override fun onInterrupt() {
        ReaderPlaybackService.sendControl(this, ReaderPlaybackService.ACTION_STOP)
    }

    override fun onDestroy() {
        if (ReaderPlaybackService.onScreenQueueExhausted != null) {
            ReaderPlaybackService.onScreenQueueExhausted = null
        }
        ReaderState.removeListener(stateListener)
        removeFloatingButton()
        prefs?.unregisterOnSharedPreferenceChangeListener(prefListener)
        super.onDestroy()
    }

    private fun startReadingCleanScreen() {
        recentlySpokenScreenParagraphs.clear()
        val paragraphs = extractCleanScreenParagraphs()
        if (paragraphs.isEmpty()) return

        paragraphs.forEach { rememberSpoken(it) }
        val cleaned = TextCleaner.cleanMarkdownOrText(paragraphs.joinToString("\n\n"))
        val chunks = TextCleaner.chunkForStreaming(cleaned)
        if (chunks.isEmpty()) return

        ReaderPlaybackService.startScreenChunks(this, ArrayList(chunks))
    }

    private fun autoScrollAndContinueScreenReading() {
        val snap = ReaderState.current
        if (!snap.isActive || snap.sourceKind != ReaderState.SourceKind.SCREEN) return

        val root = rootInActiveWindow
        val scrolledViaNode = root != null && tryScrollNode(root)
        if (!scrolledViaNode) {
            performSwipeUpGesture()
        }

        handler.postDelayed({
            val current = ReaderState.current
            if (!current.isActive || current.sourceKind != ReaderState.SourceKind.SCREEN) return@postDelayed

            val freshParagraphs = extractCleanScreenParagraphs()
                .filter { !recentlySpokenScreenParagraphs.contains(it) }
            if (freshParagraphs.isEmpty()) {
                ReaderPlaybackService.sendControl(this, ReaderPlaybackService.ACTION_STOP)
            } else {
                freshParagraphs.forEach { rememberSpoken(it) }
                val cleaned = TextCleaner.cleanMarkdownOrText(freshParagraphs.joinToString("\n\n"))
                val moreChunks = TextCleaner.chunkForStreaming(cleaned)
                ReaderPlaybackService.appendScreenChunks(this, ArrayList(moreChunks))
            }
        }, SCROLL_SETTLE_DELAY_MS)
    }

    /**
     * Smart screen text extractor: ignores top status/toolbar bars, bottom navigation bars,
     * buttons, tabs, URL bars, short clickable menu chips, and our own package.
     */
    private fun extractCleanScreenParagraphs(): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        if (root.packageName?.toString() == packageName) return emptyList()

        val metrics = resources.displayMetrics
        val screenHeight = metrics.heightPixels
        val topChromeCutoff = (screenHeight * 0.085f).toInt()
        val bottomNavCutoff = (screenHeight * 0.915f).toInt()

        val results = mutableListOf<String>()
        val seenOnScreen = HashSet<String>()
        val bounds = Rect()

        val ignoredClassTokens = listOf(
            "Button",
            "ImageButton",
            "Switch",
            "CheckBox",
            "RadioButton",
            "TabWidget",
            "ActionMenuView",
            "BottomNavigation",
            "NavigationBar",
            "Toolbar",
            "SeekBar",
            "ProgressBar"
        )
        val ignoredViewIdTokens = listOf(
            "url_bar",
            "omnibox",
            "location_bar",
            "search_box",
            "toolbar",
            "action_bar",
            "tab",
            "bottom_nav",
            "navigation",
            "status_bar",
            "menu"
        )

        fun walk(node: AccessibilityNodeInfo?, ancestorClickableControl: Boolean) {
            if (node == null || !node.isVisibleToUser) return
            if (node.packageName?.toString() == packageName) return

            val cls = node.className?.toString().orEmpty()
            val viewId = node.viewIdResourceName?.lowercase().orEmpty()

            if (ignoredClassTokens.any { cls.contains(it, ignoreCase = true) }) return
            if (viewId.isNotEmpty() && ignoredViewIdTokens.any { viewId.contains(it) }) return

            node.getBoundsInScreen(bounds)
            if (bounds.bottom <= topChromeCutoff || bounds.top >= bottomNavCutoff) {
                return
            }

            val isClickableControl = ancestorClickableControl ||
                (node.isClickable && (cls.contains("Tab", true) || bounds.height() < (screenHeight * 0.065f)))

            val raw = node.text?.toString()?.trim()
            if (!raw.isNullOrEmpty() && raw.length >= 3) {
                val looksLikeShortMenuChip = (node.isClickable || isClickableControl) &&
                    raw.length < 34 &&
                    !raw.endsWith(".") &&
                    !raw.endsWith("?") &&
                    !raw.endsWith("!") &&
                    raw.count { it == ' ' } <= 3
                val looksLikeBareUrl = raw.startsWith("http://", true) ||
                    raw.startsWith("https://", true) ||
                    (!raw.contains(' ') && raw.contains(".com", true))

                if (!looksLikeShortMenuChip && !looksLikeBareUrl && seenOnScreen.add(raw)) {
                    results.add(raw)
                }
            }

            for (i in 0 until node.childCount) {
                walk(node.getChild(i), isClickableControl)
            }
        }

        walk(root, false)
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
        recentlySpokenScreenParagraphs.add(text)
        if (recentlySpokenScreenParagraphs.size > MAX_RECENT_MEMORY) {
            val iterator = recentlySpokenScreenParagraphs.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
    }

    private fun syncFloatingButtonVisibility() {
        val shouldShow = ApiKeyStore.isFloatingEnabled(this)
        if (shouldShow) {
            showFloatingButton()
            updateFloatingBarForState(ReaderState.current)
        } else {
            removeFloatingButton()
        }
    }

    private fun showFloatingButton() {
        if (overlayRoot != null) return
        val wm = windowManager ?: return

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 20
            y = 320
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = 14f
        }

        val dragListener = createDragTouchListener(params, wm, root)

        val readPill = TextView(this).apply {
            text = "▶ Read"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(36, 22, 36, 22)
            background = GradientDrawable().apply {
                cornerRadius = 60f
                setColor(Color.parseColor("#1E293B"))
                setStroke(2, Color.parseColor("#475569"))
            }
            setOnTouchListener(dragListener)
            setOnClickListener {
                startReadingCleanScreen()
            }
        }

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 10, 16, 10)
            background = GradientDrawable().apply {
                cornerRadius = 64f
                setColor(Color.parseColor("#0F172A"))
                setStroke(2, Color.parseColor("#334155"))
            }
            visibility = View.GONE
            setOnTouchListener(dragListener)
        }

        fun makeMiniAction(label: String, textColor: Int = Color.WHITE, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(textColor)
                setPadding(22, 14, 22, 14)
                setOnTouchListener(dragListener)
                setOnClickListener { onClick() }
            }
        }

        prevBtn = makeMiniAction("⏮") {
            ReaderPlaybackService.sendControl(this, ReaderPlaybackService.ACTION_PREV)
        }
        playPauseBtn = makeMiniAction("⏸") {
            ReaderPlaybackService.sendControl(this, ReaderPlaybackService.ACTION_TOGGLE_PAUSE)
        }
        nextBtn = makeMiniAction("⏭") {
            ReaderPlaybackService.sendControl(this, ReaderPlaybackService.ACTION_NEXT)
        }
        speedBtn = makeMiniAction("1.0x", Color.parseColor("#FBBF24")) {
            ReaderPlaybackService.sendControl(this, ReaderPlaybackService.ACTION_CYCLE_SPEED)
        }
        closeBtn = makeMiniAction("✕", Color.parseColor("#FDA4AF")) {
            ReaderPlaybackService.sendControl(this, ReaderPlaybackService.ACTION_STOP)
        }

        controls.addView(prevBtn)
        controls.addView(playPauseBtn)
        controls.addView(nextBtn)
        controls.addView(speedBtn)
        controls.addView(closeBtn)

        root.addView(readPill)
        root.addView(controls)

        overlayRoot = root
        idleReadBtn = readPill
        activeControlsRow = controls
        overlayParams = params

        try {
            wm.addView(root, params)
        } catch (_: Exception) {
            overlayRoot = null
            idleReadBtn = null
            activeControlsRow = null
            overlayParams = null
        }
    }

    private fun createDragTouchListener(
        params: WindowManager.LayoutParams,
        wm: WindowManager,
        rootView: View
    ): View.OnTouchListener {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var dragged = false

        return View.OnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 16 || abs(dy) > 16) {
                        dragged = true
                    }
                    if (dragged) {
                        params.x = (initialX - dx).coerceAtLeast(0)
                        params.y = (initialY + dy).coerceAtLeast(0)
                        try {
                            wm.updateViewLayout(rootView, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) {
                        v.performClick()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun updateFloatingBarForState(snap: ReaderState.Snapshot) {
        val pill = idleReadBtn ?: return
        val controls = activeControlsRow ?: return

        if (snap.isActive) {
            pill.visibility = View.GONE
            controls.visibility = View.VISIBLE
            playPauseBtn?.text = when (snap.mode) {
                ReaderState.PlaybackMode.PAUSED -> "▶"
                ReaderState.PlaybackMode.LOADING -> "…"
                else -> "⏸"
            }
            speedBtn?.text = formatSpeedCompact(snap.speed)
        } else {
            controls.visibility = View.GONE
            pill.visibility = View.VISIBLE
        }
    }

    private fun formatSpeedCompact(speed: Float): String {
        return if (abs(speed - speed.toInt().toFloat()) < 0.03f) {
            String.format(Locale.US, "%dx", speed.toInt())
        } else if (abs((speed * 10f) - (speed * 10f).toInt().toFloat()) < 0.05f) {
            String.format(Locale.US, "%.1fx", speed)
        } else {
            String.format(Locale.US, "%.2fx", speed)
        }
    }

    private fun removeFloatingButton() {
        val root = overlayRoot ?: return
        try {
            windowManager?.removeView(root)
        } catch (_: Exception) {
        }
        overlayRoot = null
        idleReadBtn = null
        activeControlsRow = null
        overlayParams = null
    }
}
