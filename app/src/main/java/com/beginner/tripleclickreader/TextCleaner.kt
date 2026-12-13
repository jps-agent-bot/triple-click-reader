package com.beginner.tripleclickreader

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

object TextCleaner {

    const val MAX_CLEANED_CHARS = 120_000
    private const val FIRST_CHUNK_TARGET_MAX = 130
    private const val NORMAL_CHUNK_TARGET_MAX = 340

    private val FRONTMATTER_REGEX = Regex("^\\uFEFF?---\\r?\\n[\\s\\S]*?\\r?\\n---\\r?\\n")
    private val FENCED_CODE_REGEX = Regex("```[\\s\\S]*?```")
    private val MD_IMAGE_REGEX = Regex("!\\[([^\\]]*)]\\([^)]+\\)")
    private val MD_LINK_REGEX = Regex("\\[([^\\]]+)]\\((?:https?://|mailto:|file://)[^)]+\\)")
    private val SOURCE_URL_REGEX = Regex("(?i)\\bSources?:\\s*https?://\\S+")
    private val BARE_URL_REGEX = Regex("https?://\\S+|file:///\\S+")
    private val TABLE_DIVIDER_REGEX = Regex("^\\s*\\|?(?:\\s*:?-{2,}:?\\s*\\|)+\\s*:?-{2,}:?\\s*\\|?\\s*$")
    private val HEADING_LINE_REGEX = Regex("^\\s*#{1,6}\\s+(.+?)\\s*#*\\s*$")
    private val HR_LINE_REGEX = Regex("^\\s*(?:[-*_]\\s*){3,}\\s*$")
    private val CHECKBOX_CHECKED_REGEX = Regex("^(\\s*[-*+]\\s+)\\[[xX]]\\s+")
    private val CHECKBOX_UNCHECKED_REGEX = Regex("^(\\s*[-*+]\\s+)\\[\\s]\\s+")
    private val BULLET_PREFIX_REGEX = Regex("^\\s*(?:[-*+•]|\\d+[.)])\\s+")
    private val QUOTE_PREFIX_REGEX = Regex("^\\s*>+\\s?")
    private val INLINE_CODE_REGEX = Regex("`([^`]+)`")
    private val BOLD_ITALIC_REGEX = Regex("(\\*\\*\\*|___|__)|(\\*\\*)")
    private val SINGLE_EMPHASIS_REGEX = Regex("(?<=\\s|^)[*_]([^*_\\n]+)[*_](?=\\s|[.,!?;:]|$)")
    private val XML_TAG_LINE_REGEX = Regex("</?[A-Za-z_][A-Za-z0-9_:-]*(?:\\s[^>]*)?>")
    private val STANDALONE_PAGE_NUM_REGEX = Regex("(?i)^\\s*(?:page\\s+)?\\d+(?:\\s*(?:of|/)\\s*\\d+)?\\s*$")
    private val MULTI_SPACE_REGEX = Regex("[ \\t\\x0B\\f]+")
    private val MULTI_NEWLINE_REGEX = Regex("\\n{3,}")

    fun looksLikeHtml(raw: String, mimeType: String? = null, fileName: String? = null): Boolean {
        val lowerMime = mimeType?.lowercase().orEmpty()
        val lowerName = fileName?.lowercase().orEmpty()
        if (lowerMime.contains("html") || lowerName.endsWith(".html") || lowerName.endsWith(".htm")) {
            return true
        }
        val sample = raw.trimStart().take(400).lowercase()
        return sample.startsWith("<!doctype html") ||
            sample.startsWith("<html") ||
            sample.contains("<body") ||
            (sample.contains("<head") && sample.contains("</style>"))
    }

    fun cleanAuto(raw: String, mimeType: String? = null, fileName: String? = null): String {
        if (raw.isBlank()) return ""
        return if (looksLikeHtml(raw, mimeType, fileName)) {
            cleanHtml(raw)
        } else {
            cleanMarkdownOrText(raw)
        }
    }

    fun cleanHtml(rawHtml: String): String {
        if (rawHtml.isBlank()) return ""
        val doc: Document = Jsoup.parse(rawHtml)

        // Remove scripts, styles, menus, sidebars, forms, buttons, and pure chrome
        doc.select(
            "script, style, noscript, svg, canvas, iframe, nav, aside, button, form, " +
                "select, input, textarea, [role=navigation], [role=menu], [role=menubar], " +
                "[role=tablist], [aria-hidden=true], .nav, .navbar, .menu, .sidebar, .breadcrumb, .breadcrumbs"
        ).remove()

        // Only remove header/footer if they look like pure link navigation without headings or verdict prose
        for (chrome in doc.select("header, footer").toList()) {
            val hasHeadingOrVerdict = chrome.select("h1, h2, .verdict").isNotEmpty()
            if (!hasHeadingOrVerdict) {
                val totalLen = chrome.text().trim().length
                val linkLen = chrome.select("a").text().trim().length
                if (totalLen == 0 || (linkLen.toDouble() / totalLen.toDouble()) > 0.55) {
                    chrome.remove()
                }
            }
        }

        // Format tables into readable spoken rows before extracting block text
        for (table in doc.select("table").toList()) {
            val rowLines = mutableListOf<String>()
            val headers = table.select("thead th, tr:first-child th").map { it.text().trim() }
            for (tr in table.select("tr")) {
                val cells = tr.select("td")
                if (cells.isEmpty()) continue
                val parts = cells.mapIndexedNotNull { idx, td ->
                    val value = td.text().trim()
                    if (value.isEmpty()) null
                    else if (idx < headers.size && headers[idx].isNotEmpty() && !value.equals(headers[idx], true)) {
                        "${headers[idx]}: $value"
                    } else {
                        value
                    }
                }
                if (parts.isNotEmpty()) {
                    rowLines.add(ensureSentenceEnd(parts.joinToString(". ")))
                }
            }
            val replacement = doc.createElement("p").text(rowLines.joinToString("\n"))
            table.replaceWith(replacement)
        }

        val root: Element = doc.body() ?: doc
        val lines = mutableListOf<String>()
        val blockTags = setOf("h1", "h2", "h3", "h4", "h5", "h6", "p", "li", "blockquote", "pre")

        val candidates = root.select("h1, h2, h3, h4, h5, h6, p, li, blockquote")
        if (candidates.isEmpty()) {
            lines.add(root.text())
        } else {
            for (el in candidates) {
                // Skip if an ancestor is also in our extracted leaf block list (e.g. <p> inside <li>)
                var parent = el.parent()
                var hasExtractedParent = false
                while (parent != null && parent != root) {
                    if (parent.tagName().lowercase() in listOf("p", "li", "h1", "h2", "h3", "h4", "h5", "h6")) {
                        hasExtractedParent = true
                        break
                    }
                    parent = parent.parent()
                }
                if (hasExtractedParent) continue

                val text = el.text().trim()
                if (text.isEmpty()) continue
                if (el.tagName().lowercase().startsWith("h")) {
                    lines.add(ensureSentenceEnd(text))
                } else {
                    lines.add(text)
                }
            }
        }

        val joined = if (lines.isNotEmpty()) lines.joinToString("\n\n") else root.text()
        return cleanMarkdownOrText(joined)
    }

    fun cleanPdfText(rawPdfText: String): String {
        if (rawPdfText.isBlank()) return ""
        val rawLines = rawPdfText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val rebuilt = StringBuilder()
        for (line in rawLines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                rebuilt.append("\n\n")
                continue
            }
            if (STANDALONE_PAGE_NUM_REGEX.matches(trimmed)) {
                continue
            }
            if (rebuilt.isNotEmpty() && !rebuilt.endsWith("\n")) {
                if (rebuilt.endsWith("-")) {
                    rebuilt.setLength(rebuilt.length - 1)
                } else {
                    rebuilt.append(' ')
                }
            }
            rebuilt.append(trimmed)
            if (trimmed.endsWith(".") || trimmed.endsWith(":") || trimmed.endsWith("?") || trimmed.endsWith("!")) {
                rebuilt.append('\n')
            }
        }
        return cleanMarkdownOrText(rebuilt.toString())
    }

    fun cleanMarkdownOrText(raw: String): String {
        if (raw.isBlank()) return ""
        var text = raw.replace("\r\n", "\n").replace('\r', '\n')
        text = FRONTMATTER_REGEX.replace(text, "")

        // Strip large fenced code blocks so TTS does not spell out code syntax;
        // if the entire input is one fenced block, unwrap its fence markers instead.
        val withoutFences = FENCED_CODE_REGEX.replace(text) { match ->
            val inner = match.value.removePrefix("```").removeSuffix("```")
                .substringAfter('\n', "")
                .trim()
            val lineCount = inner.lines().size
            if (lineCount <= 2 && inner.length <= 160 && !inner.contains('{') && !inner.contains(';')) {
                inner
            } else {
                ""
            }
        }
        text = if (withoutFences.isBlank()) {
            text.replace("```", "")
        } else {
            withoutFences
        }

        text = XML_TAG_LINE_REGEX.replace(text, " ")
        text = MD_IMAGE_REGEX.replace(text, "$1")
        text = MD_LINK_REGEX.replace(text, "$1")
        text = SOURCE_URL_REGEX.replace(text, "")
        text = BARE_URL_REGEX.replace(text, "")
        text = INLINE_CODE_REGEX.replace(text, "$1")

        val cleanedLines = mutableListOf<String>()
        for (rawLine in text.split('\n')) {
            var line = rawLine.trim()
            if (line.isEmpty()) {
                cleanedLines.add("")
                continue
            }
            if (HR_LINE_REGEX.matches(line) || TABLE_DIVIDER_REGEX.matches(line)) {
                continue
            }
            if (STANDALONE_PAGE_NUM_REGEX.matches(line)) {
                continue
            }

            // Markdown table row: | A | B | C | -> A, B, C.
            if (line.contains('|')) {
                val cells = line.trim('|')
                    .split('|')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.all { ch -> ch == '-' || ch == ':' } }
                line = if (cells.isNotEmpty()) {
                    ensureSentenceEnd(cells.joinToString(", "))
                } else {
                    continue
                }
            }

            val headingMatch = HEADING_LINE_REGEX.matchEntire(line)
            if (headingMatch != null) {
                line = ensureSentenceEnd(headingMatch.groupValues[1].trim())
            } else {
                line = QUOTE_PREFIX_REGEX.replace(line, "")
                line = CHECKBOX_CHECKED_REGEX.replace(line, "Completed: ")
                line = CHECKBOX_UNCHECKED_REGEX.replace(line, "")
                line = BULLET_PREFIX_REGEX.replace(line, "")
            }

            line = BOLD_ITALIC_REGEX.replace(line, "")
            line = SINGLE_EMPHASIS_REGEX.replace(line, "$1")
            line = sanitizeForSpeech(line)

            if (line.isNotBlank()) {
                cleanedLines.add(line)
            }
        }

        var finalOut = cleanedLines.joinToString("\n")
        finalOut = MULTI_NEWLINE_REGEX.replace(finalOut, "\n\n").trim()
        if (finalOut.length > MAX_CLEANED_CHARS) {
            finalOut = finalOut.substring(0, MAX_CLEANED_CHARS).substringBeforeLast(' ') +
                ". Document truncated at reading limit."
        }
        return finalOut
    }

    /**
     * Critical for Gemini 3.8 TTS: strips '<', '>', and '|' so inline vocal-burst tags (<sigh>, <cough>)
     * and multi-speaker pipe syntax (|...|) can never fire accidentally on user documents.
     */
    fun sanitizeForSpeech(input: String): String {
        if (input.isEmpty()) return ""
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                '<', '>' -> sb.append(' ')
                '|' -> sb.append(", ")
                '•', '·', '▪', '▸' -> sb.append(' ')
                '—', '–' -> sb.append(", ")
                else -> sb.append(ch)
            }
        }
        return MULTI_SPACE_REGEX.replace(sb.toString(), " ").trim()
    }

    /**
     * Splits cleaned text into low-latency streaming chunks:
     * - Chunk 0 is extra short (<= 130 chars) so first audio starts in ~300-450ms.
     * - Remaining chunks are ~200-340 chars on natural sentence boundaries for smooth prosody and easy skipping.
     */
    fun chunkForStreaming(cleanedText: String): List<String> {
        val sanitized = cleanedText.trim()
        if (sanitized.isEmpty()) return emptyList()

        val sentences = splitIntoSentences(sanitized)
        if (sentences.isEmpty()) return emptyList()

        val chunks = mutableListOf<String>()
        var index = 0

        // First chunk: keep compact for sub-second first audio
        val firstSentence = sentences[0]
        if (firstSentence.length <= FIRST_CHUNK_TARGET_MAX) {
            chunks.add(firstSentence)
            index = 1
        } else {
            val splitFirst = splitLongSentence(firstSentence, FIRST_CHUNK_TARGET_MAX)
            chunks.add(splitFirst.first())
            for (k in 1 until splitFirst.size) {
                chunks.add(splitFirst[k])
            }
            index = 1
        }

        val current = StringBuilder()
        while (index < sentences.size) {
            val sentence = sentences[index]
            if (sentence.length > NORMAL_CHUNK_TARGET_MAX) {
                if (current.isNotEmpty()) {
                    chunks.add(current.toString().trim())
                    current.clear()
                }
                chunks.addAll(splitLongSentence(sentence, NORMAL_CHUNK_TARGET_MAX))
            } else if (current.isEmpty()) {
                current.append(sentence)
            } else if (current.length + 1 + sentence.length <= NORMAL_CHUNK_TARGET_MAX) {
                current.append(' ').append(sentence)
            } else {
                chunks.add(current.toString().trim())
                current.clear()
                current.append(sentence)
            }
            index++
        }

        if (current.isNotEmpty()) {
            chunks.add(current.toString().trim())
        }

        return chunks.map { sanitizeForSpeech(it) }.filter { it.any { ch -> ch.isLetterOrDigit() } }
    }

    private fun splitIntoSentences(text: String): List<String> {
        val out = mutableListOf<String>()
        for (paragraph in text.split('\n')) {
            val p = paragraph.trim()
            if (p.isEmpty()) continue
            val sb = StringBuilder()
            var i = 0
            while (i < p.length) {
                val ch = p[i]
                sb.append(ch)
                val isEndPunct = ch == '.' || ch == '!' || ch == '?'
                val nextIsBoundary = (i + 1 == p.length) || p[i + 1].isWhitespace()
                if (isEndPunct && nextIsBoundary && sb.length >= 18) {
                    out.add(sb.toString().trim())
                    sb.clear()
                }
                i++
            }
            if (sb.isNotBlank()) {
                out.add(sb.toString().trim())
            }
        }
        return out
    }

    private fun splitLongSentence(sentence: String, maxLen: Int): List<String> {
        val parts = mutableListOf<String>()
        var remaining = sentence.trim()
        while (remaining.length > maxLen) {
            var cut = remaining.lastIndexOf(", ", maxLen)
            if (cut < maxLen / 3) cut = remaining.lastIndexOf("; ", maxLen)
            if (cut < maxLen / 3) cut = remaining.lastIndexOf(": ", maxLen)
            if (cut < maxLen / 3) cut = remaining.lastIndexOf(' ', maxLen)
            if (cut <= 0) cut = maxLen
            else cut += 1
            val piece = remaining.substring(0, cut).trim()
            if (piece.isNotEmpty()) parts.add(piece)
            remaining = remaining.substring(cut).trim()
        }
        if (remaining.isNotEmpty()) parts.add(remaining)
        return parts
    }

    private fun ensureSentenceEnd(s: String): String {
        val t = s.trim()
        if (t.isEmpty()) return t
        val last = t.last()
        return if (last == '.' || last == '!' || last == '?' || last == ':') t else "$t."
    }
}
