package dev.tribeknows.engine.ingest

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

/**
 * HTML в структуру: заголовки, абзацы, пункты списков, таблицы, блоки кода.
 * Навигация, скрипты и оформление удаляются. Этим же путём идёт XHTML от Tika (PDF, Word):
 * у PDF страницы приходят как `<div class="page">`.
 */
object HtmlParser {
    private val REMOVE = "script, style, noscript, template, svg, canvas, iframe, form, button, nav, header, footer, aside, " +
        "[role=navigation], [role=banner], [role=contentinfo], [aria-hidden=true], .sidebar, .navbar, .toc, #toc, .breadcrumb, .breadcrumbs"

    fun parse(html: String, baseUri: String = ""): ParsedDocument = parse(Jsoup.parse(html, baseUri), isTika = false)

    fun parseTikaXhtml(xhtml: String): ParsedDocument = parse(Jsoup.parse(xhtml), isTika = true)

    private fun parse(doc: Document, isTika: Boolean): ParsedDocument {
        val title = doc.title().trim().takeIf { it.isNotEmpty() }
        if (!isTika) doc.select(REMOVE).remove()
        val root: Element = (if (!isTika) doc.selectFirst("main, article, [role=main]") else null) ?: doc.body()
        val walker = Walker(paged = isTika && root.selectFirst("div.page") != null)
        walker.walk(root)
        val blocks = walker.blocks
        return ParsedDocument(title ?: blocks.firstOrNull { it.kind == BlockKind.HEADING }?.text, blocks)
    }

    private class Walker(private val paged: Boolean) {
        val blocks = ArrayList<Block>()
        private var page = 0
        private val inline = StringBuilder()

        fun walk(element: Element) {
            for (child in element.childNodes()) visit(child)
            flushInline()
        }

        private fun visit(node: Node) {
            if (node is TextNode) {
                inline.append(node.wholeText)
                return
            }
            if (node !is Element) return
            val tag = node.normalName()
            when {
                paged && tag == "div" && node.hasClass("page") -> {
                    flushInline()
                    page++
                    walk(node)
                }
                tag.length == 2 && tag[0] == 'h' && tag[1] in '1'..'6' -> {
                    flushInline()
                    add(BlockKind.HEADING, clean(node.text()), level = tag[1] - '0')
                }
                tag == "pre" -> {
                    flushInline()
                    add(BlockKind.CODE, node.wholeText().trimEnd())
                }
                tag == "table" -> {
                    flushInline()
                    tableText(node)?.let { add(BlockKind.TABLE, it) }
                }
                tag == "li" -> {
                    flushInline()
                    // Вложенные списки разбираются отдельными пунктами
                    val own = node.clone().apply { select("ul, ol").remove() }
                    add(BlockKind.LIST_ITEM, "• " + clean(own.text()))
                    node.select("> ul > li, > ol > li").forEach { visit(it) }
                }
                tag == "br" -> inline.append('\n')
                tag in BLOCK_TAGS -> {
                    flushInline()
                    for (child in node.childNodes()) visit(child)
                    flushInline()
                }
                else -> for (child in node.childNodes()) visit(child)
            }
        }

        private fun flushInline() {
            val text = clean(inline.toString())
            inline.setLength(0)
            if (text.isNotEmpty()) add(BlockKind.PARAGRAPH, text)
        }

        private fun add(kind: BlockKind, text: String, level: Int = 0) {
            if (text.isBlank() || (kind == BlockKind.LIST_ITEM && text == "•")) return
            blocks += Block(kind, text, level, page = if (paged) page.coerceAtLeast(1) else null)
        }

        private fun tableText(table: Element): String? {
            val rows = table.select("tr").map { tr -> tr.select("th, td").joinToString(" | ") { clean(it.text()) } }
                .filter { it.replace("|", "").isNotBlank() }
            return if (rows.isEmpty()) null else rows.joinToString("\n") { "| $it |" }
        }

        companion object {
            private val BLOCK_TAGS = setOf(
                "p", "div", "section", "article", "main", "blockquote", "ul", "ol", "dl", "dt", "dd",
                "figure", "figcaption", "body", "details", "summary",
            )
        }
    }

    /** Схлопывает пробелы, но сохраняет переносы строк внутри абзаца. */
    fun clean(text: String): String =
        text.replace(' ', ' ').lines().map { it.replace(Regex("[ \\t]+"), " ").trim() }
            .filter { it.isNotEmpty() }.joinToString("\n")
}
