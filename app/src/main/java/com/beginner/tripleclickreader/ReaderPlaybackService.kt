package com.beginner.tripleclickreader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Build
import android.os.IBinder
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class ReaderPlaybackService : Service() {

    companion object {
        private const val CHANNEL_ID = "reader_playback_channel"
        private const val NOTIFICATION_ID = 3101

        const val ACTION_PLAY_TEMP_FILE = "com.beginner.tripleclickreader.PLAY_TEMP_FILE"
        const val ACTION_PLAY_RAW_TEXT = "com.beginner.tripleclickreader.PLAY_RAW_TEXT"
        const val ACTION_PLAY_SCREEN_CHUNKS = "com.beginner.tripleclickreader.PLAY_SCREEN_CHUNKS"
        const val ACTION_APPEND_SCREEN_CHUNKS = "com.beginner.tripleclickreader.APPEND_SCREEN_CHUNKS"
        const val ACTION_TOGGLE_PAUSE = "com.beginner.tripleclickreader.TOGGLE_PAUSE"
        const val ACTION_NEXT = "com.beginner.tripleclickreader.NEXT"
        const val ACTION_PREV = "com.beginner.tripleclickreader.PREV"
        const val ACTION_CYCLE_SPEED = "com.beginner.tripleclickreader.CYCLE_SPEED"
        const val ACTION_SET_SPEED = "com.beginner.tripleclickreader.SET_SPEED"
        const val ACTION_STOP = "com.beginner.tripleclickreader.STOP"

        const val EXTRA_TEMP_FILE_PATH = "extra_temp_file_path"
        const val EXTRA_DISPLAY_NAME = "extra_display_name"
        const val EXTRA_MIME_TYPE = "extra_mime_type"
        const val EXTRA_RAW_TEXT = "extra_raw_text"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_CHUNKS = "extra_chunks"
        const val EXTRA_SPEED = "extra_speed"

        // Callback invoked on main/service thread when screen-reading finishes the visible queue and wants auto-scroll
        @Volatile
        var onScreenQueueExhausted: (() -> Unit)? = null

        fun startTempFile(context: Context, tempFile: File, displayName: String, mimeType: String?) {
            val intent = Intent(context, ReaderPlaybackService::class.java).apply {
                action = ACTION_PLAY_TEMP_FILE
                putExtra(EXTRA_TEMP_FILE_PATH, tempFile.absolutePath)
                putExtra(EXTRA_DISPLAY_NAME, displayName)
                putExtra(EXTRA_MIME_TYPE, mimeType)
            }
            dispatchForeground(context, intent)
        }

        fun startRawText(context: Context, text: String, title: String, mimeType: String? = null) {
            // Write large raw text (>64 KB) to temp cache file to avoid Android Binder 1MB TransactionTooLargeException
            if (text.length > 60_000) {
                val cacheDir = File(context.cacheDir, "reader_intake").apply { mkdirs() }
                val ext = if (mimeType?.contains("html", true) == true) ".html" else ".txt"
                val tmp = File.createTempFile("paste_", ext, cacheDir)
                tmp.writeText(text, Charsets.UTF_8)
                startTempFile(context, tmp, title, mimeType)
                return
            }
            val intent = Intent(context, ReaderPlaybackService::class.java).apply {
                action = ACTION_PLAY_RAW_TEXT
                putExtra(EXTRA_RAW_TEXT, text)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_MIME_TYPE, mimeType)
            }
            dispatchForeground(context, intent)
        }

        fun startScreenChunks(context: Context, chunks: ArrayList<String>) {
            val intent = Intent(context, ReaderPlaybackService::class.java).apply {
                action = ACTION_PLAY_SCREEN_CHUNKS
                putStringArrayListExtra(EXTRA_CHUNKS, chunks)
            }
            dispatchForeground(context, intent)
        }

        fun appendScreenChunks(context: Context, chunks: ArrayList<String>) {
            val intent = Intent(context, ReaderPlaybackService::class.java).apply {
                action = ACTION_APPEND_SCREEN_CHUNKS
                putStringArrayListExtra(EXTRA_CHUNKS, chunks)
            }
            dispatchForeground(context, intent)
        }

        fun sendControl(context: Context, actionName: String, speed: Float? = null) {
            val intent = Intent(context, ReaderPlaybackService::class.java).apply {
                action = actionName
                if (speed != null) putExtra(EXTRA_SPEED, speed)
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                dispatchForeground(context, intent)
            }
        }

        private fun dispatchForeground(context: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val playbackExecutor = Executors.newSingleThreadExecutor()
    private val prefetchExecutor = Executors.newSingleThreadExecutor()
    private val sessionGeneration = AtomicLong(0L)
    private val pauseLock = Object()

    @Volatile
    private var activeCancelFlag = AtomicBoolean(false)

    @Volatile
    private var isPaused = false

    @Volatile
    private var activeAudioTrack: AudioTrack? = null

    @Volatile
    private var usingFallbackNow = false

    private val queueLock = Object()
    private var chunksQueue = mutableListOf<String>()
    private var currentChunkIdx = 0
    private var currentTitle = "Reader"
    private var currentSourceKind = ReaderState.SourceKind.NONE

    private var mediaSession: MediaSessionCompat? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null

    private var fallbackTts: TextToSpeech? = null

    @Volatile
    private var fallbackTtsReady = false

    @Volatile
    private var activeUtteranceDoneLatch: java.util.concurrent.CountDownLatch? = null

    private var noisyReceiverRegistered = false
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                if (ReaderState.current.mode == ReaderState.PlaybackMode.PLAYING) {
                    pausePlayback()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        initMediaSession()
        initFallbackTts()
        registerNoisyReceiver()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14 mandatory guard: ALWAYS enter foreground immediately on every startForegroundService path
        promoteToForeground()

        val act = intent?.action
        if (act == null || act == ACTION_STOP) {
            stopAllAndShutdownService()
            return START_NOT_STICKY
        }

        when (act) {
            ACTION_PLAY_TEMP_FILE -> {
                val path = intent.getStringExtra(EXTRA_TEMP_FILE_PATH)
                val name = intent.getStringExtra(EXTRA_DISPLAY_NAME) ?: "Document"
                val mime = intent.getStringExtra(EXTRA_MIME_TYPE)
                if (path.isNullOrBlank()) {
                    stopAllAndShutdownService()
                    return START_NOT_STICKY
                }
                loadAndPlayAsync(ReaderState.SourceKind.FILE_OR_TEXT, name) {
                    DocumentLoader.loadFromTempFile(applicationContext, File(path), name, mime)
                }
            }

            ACTION_PLAY_RAW_TEXT -> {
                val raw = intent.getStringExtra(EXTRA_RAW_TEXT).orEmpty()
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "Selection"
                val mime = intent.getStringExtra(EXTRA_MIME_TYPE)
                if (raw.isBlank()) {
                    stopAllAndShutdownService()
                    return START_NOT_STICKY
                }
                loadAndPlayAsync(ReaderState.SourceKind.FILE_OR_TEXT, title) {
                    DocumentLoader.loadFromRawText(raw, title, mime)
                }
            }

            ACTION_PLAY_SCREEN_CHUNKS -> {
                val incoming = intent.getStringArrayListExtra(EXTRA_CHUNKS)
                    ?.map { TextCleaner.sanitizeForSpeech(it) }
                    ?.filter { it.isNotBlank() }
                    .orEmpty()
                if (incoming.isEmpty()) {
                    stopAllAndShutdownService()
                    return START_NOT_STICKY
                }
                startQueuePlayback(
                    title = "On-Screen Text",
                    sourceKind = ReaderState.SourceKind.SCREEN,
                    newChunks = incoming,
                    startIndex = 0
                )
            }

            ACTION_APPEND_SCREEN_CHUNKS -> {
                val more = intent.getStringArrayListExtra(EXTRA_CHUNKS)
                    ?.map { TextCleaner.sanitizeForSpeech(it) }
                    ?.filter { it.isNotBlank() }
                    .orEmpty()
                if (more.isEmpty()) {
                    if (currentSourceKind == ReaderState.SourceKind.SCREEN) {
                        stopAllAndShutdownService()
                    }
                    return START_NOT_STICKY
                }
                var wasIdle = false
                var resumeIdx = 0
                var snapshotChunks: List<String> = emptyList()
                synchronized(queueLock) {
                    if (currentSourceKind == ReaderState.SourceKind.SCREEN) {
                        val prevSize = chunksQueue.size
                        chunksQueue.addAll(more)
                        snapshotChunks = chunksQueue.toList()
                        if (ReaderState.current.mode == ReaderState.PlaybackMode.LOADING ||
                            currentChunkIdx >= prevSize
                        ) {
                            wasIdle = true
                            resumeIdx = prevSize
                        }
                    }
                }
                if (wasIdle && snapshotChunks.isNotEmpty()) {
                    startQueuePlayback("On-Screen Text", ReaderState.SourceKind.SCREEN, snapshotChunks, resumeIdx)
                } else {
                    ReaderState.update { it.copy(totalChunks = synchronized(queueLock) { chunksQueue.size }) }
                }
            }

            ACTION_TOGGLE_PAUSE -> {
                val mode = ReaderState.current.mode
                if (mode == ReaderState.PlaybackMode.PLAYING || mode == ReaderState.PlaybackMode.LOADING) {
                    pausePlayback()
                } else if (mode == ReaderState.PlaybackMode.PAUSED) {
                    resumePlayback()
                } else {
                    stopAllAndShutdownService()
                }
            }

            ACTION_NEXT -> jumpRelative(+1)
            ACTION_PREV -> jumpRelative(-1)

            ACTION_CYCLE_SPEED -> {
                val nextRate = ApiKeyStore.nextSpeedPreset(ApiKeyStore.getSpeechRate(this))
                applyNewSpeed(nextRate)
            }

            ACTION_SET_SPEED -> {
                val rate = intent.getFloatExtra(EXTRA_SPEED, ApiKeyStore.getSpeechRate(this))
                applyNewSpeed(rate)
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cancelCurrentWorker()
        abandonAudioFocus()
        unregisterNoisyReceiver()
        try {
            fallbackTts?.stop()
            fallbackTts?.shutdown()
        } catch (_: Exception) {
        }
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (_: Exception) {
        }
        playbackExecutor.shutdownNow()
        prefetchExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun loadAndPlayAsync(
        sourceKind: ReaderState.SourceKind,
        initialTitle: String,
        loader: () -> DocumentLoader.LoadedDocument
    ) {
        val gen = cancelCurrentWorker()
        val cancelFlag = AtomicBoolean(false)
        activeCancelFlag = cancelFlag
        isPaused = false

        val speed = ApiKeyStore.getSpeechRate(this)
        val voice = ApiKeyStore.getVoicePreset(this).label.substringBefore(" (")

        ReaderState.update {
            ReaderState.Snapshot(
                mode = ReaderState.PlaybackMode.LOADING,
                sourceKind = sourceKind,
                title = initialTitle,
                speed = speed,
                voiceLabel = voice,
                statusNote = "Cleaning text..."
            )
        }
        refreshNotification()

        playbackExecutor.submit {
            if (sessionGeneration.get() != gen || cancelFlag.get()) return@submit
            try {
                val doc = loader()
                if (sessionGeneration.get() != gen || cancelFlag.get()) return@submit
                if (doc.chunks.isEmpty()) {
                    ReaderState.update {
                        ReaderState.Snapshot(
                            mode = ReaderState.PlaybackMode.IDLE,
                            title = doc.title,
                            speed = speed,
                            voiceLabel = voice,
                            statusNote = "No readable text found in document."
                        )
                    }
                    stopAllAndShutdownService(keepStatusNote = true)
                    return@submit
                }
                synchronized(queueLock) {
                    currentTitle = doc.title
                    currentSourceKind = sourceKind
                    chunksQueue = doc.chunks.toMutableList()
                    currentChunkIdx = 0
                }
                runPlaybackLoop(gen, cancelFlag, startIndex = 0)
            } catch (e: Exception) {
                val msg = e.message?.take(80) ?: "Could not open document."
                ReaderState.update {
                    ReaderState.Snapshot(
                        mode = ReaderState.PlaybackMode.IDLE,
                        title = initialTitle,
                        speed = speed,
                        voiceLabel = voice,
                        statusNote = msg
                    )
                }
                stopAllAndShutdownService(keepStatusNote = true)
            }
        }
    }

    private fun startQueuePlayback(
        title: String,
        sourceKind: ReaderState.SourceKind,
        newChunks: List<String>,
        startIndex: Int
    ) {
        val gen = cancelCurrentWorker()
        val cancelFlag = AtomicBoolean(false)
        activeCancelFlag = cancelFlag
        isPaused = false

        synchronized(queueLock) {
            currentTitle = title
            currentSourceKind = sourceKind
            chunksQueue = newChunks.toMutableList()
            currentChunkIdx = startIndex.coerceIn(0, (newChunks.size - 1).coerceAtLeast(0))
        }

        playbackExecutor.submit {
            runPlaybackLoop(gen, cancelFlag, startIndex)
        }
    }

    private fun runPlaybackLoop(gen: Long, cancelFlag: AtomicBoolean, startIndex: Int) {
        if (!requestAudioFocus()) {
            // Proceed anyway if OEM denies focus request unexpectedly, unless cancelled
        }

        var idx = startIndex
        var prefetchedIdx = -1
        var prefetchFuture: Future<ByteArray>? = null

        try {
            while (!cancelFlag.get() && sessionGeneration.get() == gen) {
                val total: Int
                val chunkText: String
                val title: String
                val sourceKind: ReaderState.SourceKind

                synchronized(queueLock) {
                    total = chunksQueue.size
                    if (idx < 0 || idx >= total) {
                        chunkText = ""
                        title = currentTitle
                        sourceKind = currentSourceKind
                    } else {
                        currentChunkIdx = idx
                        chunkText = chunksQueue[idx]
                        title = currentTitle
                        sourceKind = currentSourceKind
                    }
                }

                if (chunkText.isEmpty()) {
                    // Queue finished! If reading screen via Accessibility, request auto-scroll
                    val scrollHook = onScreenQueueExhausted
                    if (sourceKind == ReaderState.SourceKind.SCREEN && scrollHook != null && !cancelFlag.get()) {
                        ReaderState.update {
                            it.copy(
                                mode = ReaderState.PlaybackMode.LOADING,
                                statusNote = "Scrolling..."
                            )
                        }
                        scrollHook.invoke()
                        return
                    }
                    break
                }

                waitIfPaused(cancelFlag, gen)
                if (cancelFlag.get() || sessionGeneration.get() != gen) break

                val apiKey = ApiKeyStore.getApiKey(this)
                val provider = ApiKeyStore.detectProvider(apiKey)
                val selectedPreset = ApiKeyStore.getVoicePreset(this)
                val preferCloud = provider != ApiKeyStore.Provider.NONE && selectedPreset.id != "OFFLINE"
                val activeVoiceLabel = when {
                    !preferCloud -> "Phone Voice"
                    provider == ApiKeyStore.Provider.OPENAI -> "OpenAI (${selectedPreset.openAiVoice})"
                    else -> "Gemini (${selectedPreset.geminiVoice})"
                }

                ReaderState.update {
                    ReaderState.Snapshot(
                        mode = if (isPaused) ReaderState.PlaybackMode.PAUSED else ReaderState.PlaybackMode.PLAYING,
                        sourceKind = sourceKind,
                        title = title,
                        currentIndex = idx,
                        totalChunks = total,
                        currentPreview = chunkText.take(140),
                        speed = ApiKeyStore.getSpeechRate(this),
                        voiceLabel = activeVoiceLabel,
                        statusNote = if (preferCloud) "" else if (apiKey.isBlank()) "Using phone voice (paste OpenAI or Gemini key for studio male voice)" else "Offline phone voice"
                    )
                }
                refreshNotification()

                // Launch 1-chunk-ahead prefetch ONLY for idx + 1 while idx plays
                val nextIdx = idx + 1
                val nextChunkText = synchronized(queueLock) {
                    if (nextIdx < chunksQueue.size) chunksQueue[nextIdx] else null
                }

                var cloudSucceeded = false
                if (preferCloud) {
                    usingFallbackNow = false
                    try {
                        val preloadedBytes: ByteArray? = if (prefetchedIdx == idx && prefetchFuture != null) {
                            try {
                                prefetchFuture.get()
                            } catch (_: Exception) {
                                null
                            }
                        } else {
                            null
                        }
                        prefetchFuture = null
                        prefetchedIdx = -1

                        // Start prefetching nextIdx right away so there is zero gap after this chunk
                        if (nextChunkText != null && !cancelFlag.get()) {
                            prefetchedIdx = nextIdx
                            prefetchFuture = prefetchExecutor.submit(Callable {
                                GeminiTtsClient.prefetchSpeechPcm(apiKey, nextChunkText, selectedPreset, cancelFlag)
                            })
                        }

                        if (preloadedBytes != null && preloadedBytes.isNotEmpty()) {
                            playPcmBuffer(preloadedBytes, cancelFlag, gen)
                        } else {
                            playStreamingCloudChunk(apiKey, chunkText, selectedPreset, cancelFlag, gen)
                        }
                        cloudSucceeded = true
                    } catch (e: GeminiTtsClient.TtsException) {
                        if (cancelFlag.get() || sessionGeneration.get() != gen) break
                        val note = if (e.httpCode == 400 || e.httpCode == 401 || e.httpCode == 403) {
                            "Check API key (HTTP ${e.httpCode}) - switched to phone voice"
                        } else {
                            "Signal drop - switched to phone voice"
                        }
                        ReaderState.update { it.copy(voiceLabel = "Phone Voice", statusNote = note) }
                    } catch (_: Exception) {
                        if (cancelFlag.get() || sessionGeneration.get() != gen) break
                        ReaderState.update {
                            it.copy(voiceLabel = "Phone Voice", statusNote = "Offline fallback active")
                        }
                    }
                }

                if (!cloudSucceeded && !cancelFlag.get() && sessionGeneration.get() == gen) {
                    usingFallbackNow = true
                    speakWithFallbackTts(chunkText, cancelFlag, gen)
                }

                idx++
            }
        } finally {
            try {
                prefetchFuture?.cancel(true)
            } catch (_: Exception) {
            }
            if (!cancelFlag.get() && sessionGeneration.get() == gen) {
                stopAllAndShutdownService()
            }
        }
    }

    private fun playStreamingCloudChunk(
        apiKey: String,
        chunkText: String,
        preset: ApiKeyStore.VoicePreset,
        cancelFlag: AtomicBoolean,
        gen: Long
    ) {
        val track = createAudioTrack()
        activeAudioTrack = track
        try {
            applyTrackSpeed(track, ApiKeyStore.getSpeechRate(this))
            if (!isPaused) {
                track.play()
            }
            GeminiTtsClient.streamSpeechPcm(apiKey, chunkText, preset, cancelFlag) { pcm ->
                writePcmRespectingPause(track, pcm, cancelFlag, gen)
            }
            drainTrackSmoothly(track, cancelFlag, gen)
        } finally {
            activeAudioTrack = null
            releaseTrackSafely(track)
        }
    }

    private fun playPcmBuffer(pcm: ByteArray, cancelFlag: AtomicBoolean, gen: Long) {
        val track = createAudioTrack()
        activeAudioTrack = track
        try {
            applyTrackSpeed(track, ApiKeyStore.getSpeechRate(this))
            if (!isPaused) {
                track.play()
            }
            writePcmRespectingPause(track, pcm, cancelFlag, gen)
            drainTrackSmoothly(track, cancelFlag, gen)
        } finally {
            activeAudioTrack = null
            releaseTrackSafely(track)
        }
    }

    private fun writePcmRespectingPause(
        track: AudioTrack,
        pcm: ByteArray,
        cancelFlag: AtomicBoolean,
        gen: Long
    ) {
        var offset = 0
        val stepBytes = 4800 // 100ms slices (2400 samples * 2 bytes) for instant pause responsiveness
        while (offset < pcm.size && !cancelFlag.get() && sessionGeneration.get() == gen) {
            if (isPaused) {
                try {
                    track.pause()
                } catch (_: Exception) {
                }
                waitIfPaused(cancelFlag, gen)
                if (cancelFlag.get() || sessionGeneration.get() != gen) return
                applyTrackSpeed(track, ApiKeyStore.getSpeechRate(this))
                try {
                    track.play()
                } catch (_: Exception) {
                }
            }
            val toWrite = minOf(stepBytes, pcm.size - offset)
            val written = track.write(pcm, offset, toWrite, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) break
            offset += written
        }
    }

    private fun drainTrackSmoothly(track: AudioTrack, cancelFlag: AtomicBoolean, gen: Long) {
        // Wait briefly for hardware buffer tail to finish audible speech unless cancelled
        var waitedMs = 0
        while (!cancelFlag.get() && sessionGeneration.get() == gen && waitedMs < 320) {
            if (isPaused) {
                waitIfPaused(cancelFlag, gen)
                if (cancelFlag.get() || sessionGeneration.get() != gen) return
            }
            try {
                Thread.sleep(35)
            } catch (_: InterruptedException) {
                return
            }
            waitedMs += 35
        }
    }

    private fun createAudioTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            GeminiTtsClient.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(9600)

        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(GeminiTtsClient.SAMPLE_RATE_HZ)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun applyTrackSpeed(track: AudioTrack, rate: Float) {
        try {
            val params = PlaybackParams()
                .allowDefaults()
                .setAudioFallbackMode(PlaybackParams.AUDIO_FALLBACK_MODE_DEFAULT)
                .setPitch(1.0f)
                .setSpeed(rate.coerceIn(0.6f, 2.25f))
            track.playbackParams = params
        } catch (_: Exception) {
        }
    }

    private fun releaseTrackSafely(track: AudioTrack) {
        try {
            track.pause()
            track.flush()
        } catch (_: Exception) {
        }
        try {
            track.release()
        } catch (_: Exception) {
        }
    }

    private fun speakWithFallbackTts(text: String, cancelFlag: AtomicBoolean, gen: Long) {
        // Wait up to 1.5s if system TTS is still warming up on cold boot
        var waitInit = 0
        while (!fallbackTtsReady && waitInit < 1500 && !cancelFlag.get()) {
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                return
            }
            waitInit += 50
        }
        val engine = fallbackTts ?: return
        if (!fallbackTtsReady) return

        while (!cancelFlag.get() && sessionGeneration.get() == gen) {
            waitIfPaused(cancelFlag, gen)
            if (cancelFlag.get() || sessionGeneration.get() != gen) return

            val latch = java.util.concurrent.CountDownLatch(1)
            activeUtteranceDoneLatch = latch
            val uttId = UUID.randomUUID().toString()
            engine.setSpeechRate(ApiKeyStore.getSpeechRate(this))
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, uttId)

            while (latch.count > 0 && !cancelFlag.get() && sessionGeneration.get() == gen && !isPaused) {
                try {
                    latch.await(80, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    return
                }
            }

            if (cancelFlag.get() || sessionGeneration.get() != gen) {
                try {
                    engine.stop()
                } catch (_: Exception) {
                }
                return
            }

            if (isPaused) {
                try {
                    engine.stop()
                } catch (_: Exception) {
                }
                // Loop repeats current chunk once resumed
                continue
            }
            return
        }
    }

    private fun pausePlayback() {
        isPaused = true
        synchronized(pauseLock) {
            pauseLock.notifyAll()
        }
        try {
            activeAudioTrack?.pause()
        } catch (_: Exception) {
        }
        if (usingFallbackNow) {
            try {
                fallbackTts?.stop()
            } catch (_: Exception) {
            }
            activeUtteranceDoneLatch?.countDown()
        }
        ReaderState.update {
            if (it.isActive) it.copy(mode = ReaderState.PlaybackMode.PAUSED) else it
        }
        refreshNotification()
    }

    private fun resumePlayback() {
        isPaused = false
        try {
            activeAudioTrack?.let { track ->
                applyTrackSpeed(track, ApiKeyStore.getSpeechRate(this))
                track.play()
            }
        } catch (_: Exception) {
        }
        synchronized(pauseLock) {
            pauseLock.notifyAll()
        }
        ReaderState.update {
            if (it.isActive) it.copy(mode = ReaderState.PlaybackMode.PLAYING) else it
        }
        refreshNotification()
    }

    private fun jumpRelative(delta: Int) {
        val snapshotChunks: List<String>
        val targetIdx: Int
        val title: String
        val sourceKind: ReaderState.SourceKind

        synchronized(queueLock) {
            if (chunksQueue.isEmpty()) return
            snapshotChunks = chunksQueue.toList()
            targetIdx = (currentChunkIdx + delta).coerceIn(0, chunksQueue.size - 1)
            title = currentTitle
            sourceKind = currentSourceKind
        }
        startQueuePlayback(title, sourceKind, snapshotChunks, targetIdx)
    }

    private fun applyNewSpeed(rate: Float) {
        val clamped = rate.coerceIn(0.6f, 2.25f)
        ApiKeyStore.setSpeechRate(this, clamped)
        activeAudioTrack?.let { applyTrackSpeed(it, clamped) }
        ReaderState.update { it.copy(speed = clamped) }
        refreshNotification()
    }

    private fun waitIfPaused(cancelFlag: AtomicBoolean, gen: Long) {
        synchronized(pauseLock) {
            while (isPaused && !cancelFlag.get() && sessionGeneration.get() == gen) {
                try {
                    pauseLock.wait(150)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    private fun cancelCurrentWorker(): Long {
        val nextGen = sessionGeneration.incrementAndGet()
        activeCancelFlag.set(true)
        isPaused = false
        synchronized(pauseLock) {
            pauseLock.notifyAll()
        }
        try {
            activeAudioTrack?.pause()
            activeAudioTrack?.flush()
        } catch (_: Exception) {
        }
        try {
            fallbackTts?.stop()
        } catch (_: Exception) {
        }
        activeUtteranceDoneLatch?.countDown()
        return nextGen
    }

    private fun stopAllAndShutdownService(keepStatusNote: Boolean = false) {
        cancelCurrentWorker()
        abandonAudioFocus()
        synchronized(queueLock) {
            chunksQueue.clear()
            currentChunkIdx = 0
            currentSourceKind = ReaderState.SourceKind.NONE
        }
        val speed = ApiKeyStore.getSpeechRate(this)
        val voice = ApiKeyStore.getVoicePreset(this).label.substringBefore(" (")
        ReaderState.update { prev ->
            ReaderState.Snapshot(
                mode = ReaderState.PlaybackMode.IDLE,
                speed = speed,
                voiceLabel = voice,
                statusNote = if (keepStatusNote) prev.statusNote else ""
            )
        }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun initFallbackTts() {
        // Explicitly bind Google Speech Services first so Samsung phones don't default to robotic Bixby TTS
        fallbackTts = TextToSpeech(
            applicationContext,
            { status ->
                if (status == TextToSpeech.SUCCESS) {
                    configureBestMaleDeviceVoice(fallbackTts)
                } else {
                    // Fallback to system default engine if Google TTS package is disabled/absent
                    fallbackTts = TextToSpeech(applicationContext) { st2 ->
                        if (st2 == TextToSpeech.SUCCESS) {
                            configureBestMaleDeviceVoice(fallbackTts)
                        }
                    }
                }
            },
            "com.google.android.tts"
        )
    }

    private fun configureBestMaleDeviceVoice(engine: TextToSpeech?) {
        if (engine == null) return
        try {
            engine.language = Locale.US
            val voices = engine.voices?.filter { v ->
                v.locale != null && v.locale.language.equals("en", ignoreCase = true)
            }.orEmpty()

            val preferredMaleTokens = listOf("iom", "iog", "iol", "tpd", "male", "en-us-x-d")
            val best = voices.maxByOrNull { v: Voice ->
                var score = v.quality
                if (v.locale.country.equals("US", ignoreCase = true)) score += 150
                val lowerName = v.name.lowercase()
                if (preferredMaleTokens.any { lowerName.contains(it) }) score += 250
                if (!v.isNetworkConnectionRequired) score += 40
                score
            }
            if (best != null) {
                engine.voice = best
            }
        } catch (_: Exception) {
        }

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                activeUtteranceDoneLatch?.countDown()
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                activeUtteranceDoneLatch?.countDown()
            }
        })
        fallbackTtsReady = true
    }

    private fun initMediaSession() {
        mediaSession = MediaSessionCompat(this, "BriefingReaderSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = resumePlayback()
                override fun onPause() = pausePlayback()
                override fun onSkipToNext() = jumpRelative(+1)
                override fun onSkipToPrevious() = jumpRelative(-1)
                override fun onStop() = stopAllAndShutdownService()
            })
            isActive = true
        }
    }

    private fun requestAudioFocus(): Boolean {
        val am = audioManager ?: return false
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    if (ReaderState.current.mode == ReaderState.PlaybackMode.PLAYING) {
                        pausePlayback()
                    }
                }
            }
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(listener)
                .build()
            focusRequest = req
            am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) ==
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
        }
    }

    private fun registerNoisyReceiver() {
        if (!noisyReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            noisyReceiverRegistered = true
        }
    }

    private fun unregisterNoisyReceiver() {
        if (noisyReceiverRegistered) {
            try {
                unregisterReceiver(noisyReceiver)
            } catch (_: Exception) {
            }
            noisyReceiverRegistered = false
        }
    }

    private fun promoteToForeground() {
        val notification = buildNotification()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
    }

    private fun refreshNotification() {
        updateMediaSessionState()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun updateMediaSessionState() {
        val snap = ReaderState.current
        val pbState = when (snap.mode) {
            ReaderState.PlaybackMode.PLAYING -> PlaybackStateCompat.STATE_PLAYING
            ReaderState.PlaybackMode.PAUSED -> PlaybackStateCompat.STATE_PAUSED
            ReaderState.PlaybackMode.LOADING -> PlaybackStateCompat.STATE_BUFFERING
            ReaderState.PlaybackMode.IDLE -> PlaybackStateCompat.STATE_STOPPED
        }
        mediaSession?.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, snap.title)
                .putString(
                    MediaMetadataCompat.METADATA_KEY_ARTIST,
                    String.format(Locale.US, "%.2gx • %s", snap.speed, snap.voiceLabel)
                )
                .build()
        )
        mediaSession?.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackStateCompat.ACTION_STOP
                )
                .setState(pbState, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, snap.speed)
                .build()
        )
    }

    private fun buildNotification(): Notification {
        val snap = ReaderState.current
        val openAppPi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val prevPi = serviceActionPi(1, ACTION_PREV)
        val pauseResumePi = serviceActionPi(2, ACTION_TOGGLE_PAUSE)
        val nextPi = serviceActionPi(3, ACTION_NEXT)
        val stopPi = serviceActionPi(4, ACTION_STOP)

        val isPausedOrIdle = snap.mode == ReaderState.PlaybackMode.PAUSED
        val pauseIcon = if (isPausedOrIdle) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause
        val pauseTitle = if (isPausedOrIdle) "Play" else "Pause"

        val subtitle = if (snap.totalChunks > 0) {
            String.format(Locale.US, "Part %d/%d • %.2gx", snap.currentIndex + 1, snap.totalChunks, snap.speed)
        } else {
            snap.statusNote.ifBlank { "Preparing audio..." }
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(snap.title)
            .setContentText(subtitle)
            .setSubText(snap.currentPreview)
            .setContentIntent(openAppPi)
            .setDeleteIntent(stopPi)
            .setOngoing(snap.mode == ReaderState.PlaybackMode.PLAYING || snap.mode == ReaderState.PlaybackMode.LOADING)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_previous, "Back", prevPi)
            .addAction(pauseIcon, pauseTitle, pauseResumePi)
            .addAction(android.R.drawable.ic_media_next, "Next", nextPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPi)
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun serviceActionPi(reqCode: Int, actionName: String): PendingIntent {
        val intent = Intent(this, ReaderPlaybackService::class.java).apply { action = actionName }
        return PendingIntent.getService(
            this,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Reader Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Lock-screen and background controls while reading documents aloud"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }
}
