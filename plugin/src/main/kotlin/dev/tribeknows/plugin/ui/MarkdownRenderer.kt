package dev.tribeknows.plugin.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.UIUtil
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.html.HtmlGenerator
import org.intellij.markdown.parser.MarkdownParser

/** Ответ модели в HTML для JEditorPane: Markdown, а номера источников `[1]` — ссылки. */
object MarkdownRenderer {
    const val CITE_SCHEME = "tribe-cite:"
    private val flavour = GFMFlavourDescriptor()
    private val citation = Regex("""\[(\d{1,3}(?:\s*[,;]\s*\d{1,3})*)](?!\()""")
    private val fence = Regex("^\\s*(```|~~~)")

    fun toHtml(markdown: String, linkCitations: Boolean): String {
        val source = if (linkCitations) linkCitations(markdown) else markdown
        val tree = MarkdownParser(flavour).buildMarkdownTreeFromString(source)
        return HtmlGenerator(source, tree, flavour).generateHtml()
    }

    /** `[1]` и `[2, 3]` вне блоков кода превращаются в ссылки `tribe-cite:N`. */
    fun linkCitations(markdown: String): String {
        var inCode = false
        return markdown.lines().joinToString("\n") { line ->
            if (fence.containsMatchIn(line)) {
                inCode = !inCode
                line
            } else if (inCode) line
            else citation.replace(line) { m ->
                m.groupValues[1].split(',', ';').map { it.trim() }.joinToString("") { n -> "[\\[$n\\]]($CITE_SCHEME$n)" }
            }
        }
    }

    /** Стили под текущую тему IDE. */
    fun css(): String {
        val code = UIUtil.getPanelBackground().let { if (JBColor.isBright()) "#f2f3f5" else "#2b2d30" }
        return "body { font-family: ${UIUtil.getLabelFont().family}; font-size: ${UIUtil.getLabelFont().size}pt; margin: 0; } " +
            "pre { background: $code; padding: 6px; } code { background: $code; } p { margin-top: 2px; margin-bottom: 4px; } " +
            "a { text-decoration: none; }"
    }
}
