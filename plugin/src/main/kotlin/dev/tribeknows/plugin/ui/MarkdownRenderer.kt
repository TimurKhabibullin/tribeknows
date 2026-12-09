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
        return sanitize(HtmlGenerator(source, tree, flavour).generateHtml())
    }

    /**
     * Ответ модели может быть подсказан чужим файлом или документом (prompt injection). Картинка по внешнему
     * адресу загрузилась бы при показе и унесла данные в адресе без клика, поэтому теги, которые
     * что-то загружают или исполняют, превращаются в текст. Ссылки остаются: по ним переходят только кликом.
     */
    fun sanitize(html: String): String = html
        .replace(IMG) { m ->
            val src = SRC.find(m.value)?.groupValues?.get(1).orEmpty()
            "[картинка: " + escape(src) + "]"
        }
        .replace(ACTIVE) { m -> escape(m.value) }
        // Swing грузит картинки и из CSS и атрибута background; текст вне тегов (код в ответе) не трогается
        .replace(TAG) { m -> m.value.replace(LOADING_ATTR, "") }

    private val IMG = Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val SRC = Regex("src\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
    private val ACTIVE = Regex(
        "</?(?:img|script|style|iframe|frame|frameset|object|embed|applet|link|meta|base|form|input|button|textarea|select|svg|video|audio|source)\\b[^>]*>",
        RegexOption.IGNORE_CASE,
    )

    private val TAG = Regex("<[a-zA-Z][^>]*>")
    private val LOADING_ATTR = Regex("\\s(?:style|background)\\s*=\\s*(?:\"[^\"]*\"|'[^']*'|[^\\s>]+)", RegexOption.IGNORE_CASE)

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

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
