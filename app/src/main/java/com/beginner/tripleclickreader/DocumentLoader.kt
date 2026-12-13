package com.beginner.tripleclickreader

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

object DocumentLoader {

    const val MAX_FILE_BYTES = 25L * 1024L * 1024L // 25 MB hard safety cap
    private const val MAX_PDF_PAGES = 80

    data class LoadedDocument(
        val title: String,
        val cleanedText: String,
        val chunks: List<String>
    )

    @Volatile
    private var pdfInitialized = false

    private fun ensurePdfInitialized(context: Context) {
        if (!pdfInitialized) {
            synchronized(this) {
                if (!pdfInitialized) {
                    PDFBoxResourceLoader.init(context.applicationContext)
                    pdfInitialized = true
                }
            }
        }
    }

    /**
     * Copies an incoming content:// or file:// URI into a private temporary cache file synchronously
     * while the caller's URI read grant is still active, so background parsing never hits SecurityException.
     */
    fun copyUriToTempCache(context: Context, uri: Uri): Pair<File, String> {
        val resolver = context.contentResolver
        var displayName = "Document"
        var declaredSize = -1L

        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                            displayName = cursor.getString(nameIdx) ?: displayName
                        }
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            declaredSize = cursor.getLong(sizeIdx)
                        }
                    }
                }
        } catch (_: Exception) {
        }

        if (displayName == "Document") {
            uri.lastPathSegment?.takeIf { it.isNotBlank() }?.let { seg ->
                displayName = seg.substringAfterLast('/')
            }
        }

        if (declaredSize > MAX_FILE_BYTES) {
            throw IllegalArgumentException("File exceeds 25 MB safety limit.")
        }

        val mime = resolver.getType(uri).orEmpty().lowercase()
        val ext = when {
            mime.contains("pdf") || displayName.lowercase().endsWith(".pdf") -> ".pdf"
            mime.contains("html") || displayName.lowercase().endsWith(".html") || displayName.lowercase().endsWith(".htm") -> ".html"
            displayName.lowercase().endsWith(".md") -> ".md"
            else -> ".tmp"
        }

        val cacheDir = File(context.cacheDir, "reader_intake").apply { mkdirs() }
        // Clean stale temp files older than 15 minutes
        val cutoff = System.currentTimeMillis() - 15 * 60 * 1000L
        cacheDir.listFiles()?.forEach { old ->
            if (old.lastModified() < cutoff) {
                try {
                    old.delete()
                } catch (_: Exception) {
                }
            }
        }

        val tempFile = File.createTempFile("doc_", ext, cacheDir)
        var totalCopied = 0L
        val input = resolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Unable to read selected file.")

        input.use { ins ->
            FileOutputStream(tempFile).use { outs ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val read = ins.read(buf)
                    if (read < 0) break
                    totalCopied += read
                    if (totalCopied > MAX_FILE_BYTES) {
                        tempFile.delete()
                        throw IllegalArgumentException("File exceeds 25 MB safety limit.")
                    }
                    outs.write(buf, 0, read)
                }
            }
        }

        return Pair(tempFile, displayName)
    }

    fun loadFromTempFile(context: Context, tempFile: File, displayName: String, mimeType: String? = null): LoadedDocument {
        val allowedRoot = File(context.cacheDir, "reader_intake").canonicalPath
        if (!tempFile.canonicalPath.startsWith(allowedRoot)) {
            throw IllegalArgumentException("Invalid temporary file location.")
        }
        try {
            if (!tempFile.exists() || tempFile.length() == 0L) {
                throw IllegalArgumentException("Selected file is empty.")
            }
            if (tempFile.length() > MAX_FILE_BYTES) {
                throw IllegalArgumentException("File exceeds 25 MB safety limit.")
            }

            val headerBytes = ByteArray(16)
            val headerLen = tempFile.inputStream().use { it.read(headerBytes) }.coerceAtLeast(0)
            val magicAscii = String(headerBytes, 0, headerLen, StandardCharsets.ISO_8859_1)

            val isPdf = magicAscii.startsWith("%PDF-") ||
                mimeType?.lowercase()?.contains("pdf") == true ||
                displayName.lowercase().endsWith(".pdf")

            val cleaned = if (isPdf) {
                extractPdfText(context, tempFile)
            } else {
                val rawText = readUtf8Bounded(tempFile)
                TextCleaner.cleanAuto(rawText, mimeType = mimeType, fileName = displayName)
            }

            val chunks = TextCleaner.chunkForStreaming(cleaned)
            return LoadedDocument(
                title = displayName.substringBeforeLast('.').take(60).ifBlank { "Document" },
                cleanedText = cleaned,
                chunks = chunks
            )
        } finally {
            try {
                tempFile.delete()
            } catch (_: Exception) {
            }
        }
    }

    fun loadFromRawText(rawText: String, title: String = "Text", mimeType: String? = null): LoadedDocument {
        val cleaned = TextCleaner.cleanAuto(rawText, mimeType = mimeType, fileName = null)
        val chunks = TextCleaner.chunkForStreaming(cleaned)
        return LoadedDocument(
            title = title,
            cleanedText = cleaned,
            chunks = chunks
        )
    }

    private fun extractPdfText(context: Context, pdfFile: File): String {
        ensurePdfInitialized(context)
        PDDocument.load(pdfFile, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
            if (doc.isEncrypted) {
                throw IllegalArgumentException("Encrypted PDF cannot be read without unlocking it first.")
            }
            val totalPages = doc.numberOfPages
            if (totalPages <= 0) return ""
            val stripper = PDFTextStripper().apply {
                sortByPosition = true
                startPage = 1
                endPage = totalPages.coerceAtMost(MAX_PDF_PAGES)
            }
            val raw = stripper.getText(doc)
            val cleaned = TextCleaner.cleanPdfText(raw)
            return if (totalPages > MAX_PDF_PAGES && cleaned.isNotBlank()) {
                "$cleaned\n\nReached 80 page safety limit."
            } else {
                cleaned
            }
        }
    }

    private fun readUtf8Bounded(file: File): String {
        val maxReadBytes = 2 * 1024 * 1024 // 2 MB of raw text is >2M chars
        val out = ByteArrayOutputStream()
        file.inputStream().use { ins ->
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (total < maxReadBytes) {
                val toRead = minOf(buf.size, maxReadBytes - total)
                val n = ins.read(buf, 0, toRead)
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
            }
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }
}
