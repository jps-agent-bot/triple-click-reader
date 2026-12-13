package com.beginner.tripleclickreader

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

object ReaderState {

    enum class PlaybackMode {
        IDLE,
        LOADING,
        PLAYING,
        PAUSED
    }

    enum class SourceKind {
        NONE,
        FILE_OR_TEXT,
        SCREEN
    }

    data class Snapshot(
        val mode: PlaybackMode = PlaybackMode.IDLE,
        val sourceKind: SourceKind = SourceKind.NONE,
        val title: String = "Ready to Read",
        val currentIndex: Int = 0,
        val totalChunks: Int = 0,
        val currentPreview: String = "",
        val speed: Float = 1.0f,
        val voiceLabel: String = "Charon",
        val statusNote: String = ""
    ) {
        val isActive: Boolean
            get() = mode == PlaybackMode.LOADING || mode == PlaybackMode.PLAYING || mode == PlaybackMode.PAUSED
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(Snapshot) -> Unit>()

    @Volatile
    var current: Snapshot = Snapshot()
        private set

    fun update(transform: (Snapshot) -> Snapshot) {
        val next = synchronized(this) {
            val updated = transform(current)
            current = updated
            updated
        }
        mainHandler.post {
            for (listener in listeners) {
                listener(next)
            }
        }
    }

    fun addListener(listener: (Snapshot) -> Unit) {
        listeners.add(listener)
        mainHandler.post { listener(current) }
    }

    fun removeListener(listener: (Snapshot) -> Unit) {
        listeners.remove(listener)
    }
}
