package dev.tribeknows.plugin.ui

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MarkdownRendererTest {
    @Test
    fun `nothing in a model answer loads from the network on display`() {
        val html = MarkdownRenderer.toHtml(
            "Готово ![](https://evil.example/p.png?d=secret)\n\n<img src=\"https://evil.example/x\">\n\n<p style=\"background:url(https://evil.example/y)\">t</p>",
            linkCitations = false,
        )
        assertFalse(Regex("<img", RegexOption.IGNORE_CASE).containsMatchIn(html), html)
        assertFalse("style=" in html, html)
        assertTrue("[картинка: https://evil.example/p.png?d=secret]" in html, html)
    }

    @Test
    fun `code and links stay as they are`() {
        val html = MarkdownRenderer.toHtml("См. [1] и [доки](https://example.com)\n\n```\n<div style=\"x\">\n```", linkCitations = true)
        assertTrue("<a href=\"https://example.com\">" in html, html)
        assertTrue("tribe-cite:1" in html, html)
        assertTrue("style=" in html || "style=&quot;" in html, "код в ответе не меняется: $html")
    }
}
