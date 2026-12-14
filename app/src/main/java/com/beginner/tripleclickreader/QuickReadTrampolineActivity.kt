package com.beginner.tripleclickreader

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.widget.Toast

/**
 * Zero-UI translucent trampoline activity so:
 * - Highlighting text -> "Read Aloud" (ACTION_PROCESS_TEXT) starts speaking in 0 extra clicks without leaving the current app.
 * - Sharing / Opening MD, PDF, HTML, or TXT files copies the content:// stream immediately while the temporary URI grant is alive,
 *   then hands off to ReaderPlaybackService so background extraction never hits SecurityException.
 */
class QuickReadTrampolineActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncomingIntent(intent)
        // Stay alive 250ms while ReaderPlaybackService promotes to foreground so OEMs never throttle initial network socket
        Handler(Looper.getMainLooper()).postDelayed({
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }, 250L)
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming == null) return
        try {
            when (incoming.action) {
                Intent.ACTION_PROCESS_TEXT -> {
                    val selected = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        incoming.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
                    } else {
                        null
                    }
                    if (!selected.isNullOrBlank()) {
                        ReaderPlaybackService.startRawText(
                            context = applicationContext,
                            text = selected,
                            title = "Highlighted Text"
                        )
                    }
                }

                Intent.ACTION_SEND -> {
                    val streamUri = incoming.extractStreamUri()
                    if (streamUri != null) {
                        startFromUri(streamUri, incoming.type)
                        openPlayerIfOverlayOff()
                        return
                    }

                    val htmlText = incoming.getStringExtra(Intent.EXTRA_HTML_TEXT)
                    val sharedText = incoming.getStringExtra(Intent.EXTRA_TEXT)
                    val subject = incoming.getStringExtra(Intent.EXTRA_SUBJECT)?.takeIf { it.isNotBlank() }

                    when {
                        !htmlText.isNullOrBlank() -> {
                            ReaderPlaybackService.startRawText(
                                context = applicationContext,
                                text = htmlText,
                                title = subject ?: "Shared Content",
                                mimeType = "text/html"
                            )
                            openPlayerIfOverlayOff()
                        }
                        !sharedText.isNullOrBlank() -> {
                            ReaderPlaybackService.startRawText(
                                context = applicationContext,
                                text = sharedText,
                                title = subject ?: "Shared Text",
                                mimeType = incoming.type
                            )
                            openPlayerIfOverlayOff()
                        }
                    }
                }

                Intent.ACTION_VIEW -> {
                    val dataUri = incoming.data
                    if (dataUri != null) {
                        startFromUri(dataUri, incoming.type)
                        openPlayerIfOverlayOff()
                    }
                }
            }
        } catch (e: Exception) {
            Toast.makeText(
                applicationContext,
                e.message?.take(80) ?: "Could not read selected item",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun startFromUri(uri: Uri, explicitMime: String?) {
        val (tempFile, displayName) = DocumentLoader.copyUriToTempCache(this, uri)
        val resolvedMime = explicitMime ?: contentResolver.getType(uri)
        ReaderPlaybackService.startTempFile(
            context = applicationContext,
            tempFile = tempFile,
            displayName = displayName,
            mimeType = resolvedMime
        )
    }

    private fun openPlayerIfOverlayOff() {
        val overlayActive = isAccessibilityEnabled() && ApiKeyStore.isFloatingEnabled(this)
        if (!overlayActive) {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
            )
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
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

    private fun Intent.extractStreamUri(): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(Intent.EXTRA_STREAM)
        }
    }
}
