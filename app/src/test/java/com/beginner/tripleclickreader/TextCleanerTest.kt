package com.beginner.tripleclickreader

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextCleanerTest {

    @Test
    fun cleansMarkdownAndStripsUrlsAndVocalBurstTriggers() {
        val md = """
            ---
            title: Secret Meta
            version: 1.0
            ---
            # Weekly Briefing

            Read the **main summary** at [JPS Dashboard](https://example.com/long/path?a=1&b=2).
            Source: https://github.com/njacobs1115/repo/blob/main/file.py

            | Town | Fee |
            | --- | --- |
            | Attleboro | $50 |

            <SYSTEM_MESSAGE>
            Check `List<String>` and <sigh> tags | overlapping | pipes.
            </SYSTEM_MESSAGE>

            ```python
            def noisy_code():
                val = {"a": [1, 2, 3]}
                print(val)
                return val
            ```
        """.trimIndent()

        val cleaned = TextCleaner.cleanMarkdownOrText(md)
        assertTrue(cleaned.contains("Weekly Briefing."))
        assertTrue(cleaned.contains("main summary"))
        assertTrue(cleaned.contains("JPS Dashboard"))
        assertTrue(cleaned.contains("Attleboro, \$50."))
        assertFalse(cleaned.contains("https://"))
        assertFalse(cleaned.contains("Secret Meta"))
        assertFalse(cleaned.contains("noisy_code"))
        assertFalse(cleaned.contains("<"))
        assertFalse(cleaned.contains(">"))
        assertFalse(cleaned.contains("|"))
    }

    @Test
    fun preservesBriefingHeaderWithVerdictWhileStrippingMenus() {
        val html = """
            <!doctype html>
            <html>
            <head><style>body { color: #111; }</style></head>
            <body>
              <nav><a href="/home">Home</a> <a href="/menu">Settings Menu</a></nav>
              <header>
                <p class="kicker">Plan Critique</p>
                <h1>Move off legacy host and keep it simple</h1>
                <p class="verdict"><strong>Bottom line:</strong> Use your existing server at zero extra cost.</p>
              </header>
              <main>
                <h2>First Facts</h2>
                <ul><li>Already running cleanly today.</li></ul>
              </main>
              <footer><a href="/a">Privacy</a> <a href="/b">Terms</a> <a href="/c">Logout</a></footer>
            </body>
            </html>
        """.trimIndent()

        val cleaned = TextCleaner.cleanHtml(html)
        assertTrue(cleaned.contains("Move off legacy host and keep it simple."))
        assertTrue(cleaned.contains("Bottom line: Use your existing server at zero extra cost."))
        assertTrue(cleaned.contains("First Facts."))
        assertFalse(cleaned.contains("Settings Menu"))
        assertFalse(cleaned.contains("Logout"))
        assertFalse(cleaned.contains("color: #111"))
    }

    @Test
    fun chunksFirstSentenceCompactForLowLatency() {
        val longText = "Bottom line: everything is green and ready to launch today. " +
            "Second paragraph covers the detailed breakdown across every town and permit office so nothing gets missed during the week. " +
            "Third sentence adds final confirmation."

        val chunks = TextCleaner.chunkForStreaming(longText)
        assertTrue(chunks.isNotEmpty())
        assertTrue("First chunk should be <= 130 chars for fast first audio", chunks[0].length <= 130)
        assertTrue(chunks[0].startsWith("Bottom line:"))
    }
}
