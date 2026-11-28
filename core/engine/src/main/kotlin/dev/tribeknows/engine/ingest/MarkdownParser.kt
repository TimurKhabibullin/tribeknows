package dev.tribeknows.engine.ingest

/** Markdown и простой текст с номерами строк: ссылка из ответа открывает файл на нужной строке. */
object MarkdownParser {
    private val atxHeading = Regex("""^ {0,3}(#{1,6})\s+(.*?)\s*#*\s*$""")
    private val fence = Regex("""^ {0,3}(```+|~~~+)""")
    private val listItem = Regex("""^\s{0,6}([-*+]|\d{1,3}[.)])\s+""")
    private val tableRow = Regex("""^\s*\|.*\|\s*$""")
    private val tableSeparator = Regex("""^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)*\|?\s*$""")
    private val setextH1 = Regex("""^ {0,3}=+\s*$""")
    private val setextH2 = Regex("""^ {0,3}-{2,}\s*$""")
    private val frontMatter = Regex("""^---\s*$""")

    fun parse(text: String): ParsedDocument {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val blocks = ArrayList<Block>()
        var i = 0
        // YAML-заголовок в начале файла — служебные данные, не текст
        if (lines.isNotEmpty() && frontMatter.matches(lines[0])) {
            val end = (1 until lines.size).firstOrNull { frontMatter.matches(lines[it]) }
            if (end != null) i = end + 1
        }
        val paragraph = ArrayList<String>()
        var paragraphStart = 0

        fun flushParagraph() {
            if (paragraph.isNotEmpty()) {
                val t = paragraph.joinToString("\n").trim()
                if (t.isNotEmpty()) blocks += Block(BlockKind.PARAGRAPH, t, lineStart = paragraphStart + 1, lineEnd = paragraphStart + paragraph.size)
                paragraph.clear()
            }
        }

        while (i < lines.size) {
            val line = lines[i]
            val fenceMatch = fence.find(line)
            when {
                fenceMatch != null -> {
                    flushParagraph()
                    val marker = fenceMatch.groupValues[1]
                    val start = i
                    i++
                    while (i < lines.size && !lines[i].trimStart().startsWith(marker)) i++
                    val body = lines.subList(start, minOf(i + 1, lines.size)).joinToString("\n")
                    blocks += Block(BlockKind.CODE, body, lineStart = start + 1, lineEnd = minOf(i + 1, lines.size))
                }
                atxHeading.matches(line) -> {
                    flushParagraph()
                    val m = atxHeading.find(line)!!
                    blocks += Block(BlockKind.HEADING, m.groupValues[2].trim(), level = m.groupValues[1].length, lineStart = i + 1, lineEnd = i + 1)
                }
                paragraph.size == 1 && (setextH1.matches(line) || setextH2.matches(line)) && !listItem.containsMatchIn(paragraph[0]) -> {
                    val title = paragraph[0].trim()
                    paragraph.clear()
                    blocks += Block(BlockKind.HEADING, title, level = if (setextH1.matches(line)) 1 else 2, lineStart = i, lineEnd = i + 1)
                }
                tableRow.matches(line) -> {
                    flushParagraph()
                    val start = i
                    while (i + 1 < lines.size && (tableRow.matches(lines[i + 1]) || tableSeparator.matches(lines[i + 1]))) i++
                    val rows = lines.subList(start, i + 1).filterNot { tableSeparator.matches(it) }
                    blocks += Block(BlockKind.TABLE, rows.joinToString("\n") { it.trim() }, lineStart = start + 1, lineEnd = i + 1)
                }
                listItem.containsMatchIn(line) && (paragraph.isEmpty() || listItem.containsMatchIn(paragraph[0])) -> {
                    flushParagraph()
                    val start = i
                    val item = StringBuilder(line.trim())
                    // Продолжение пункта — строки с отступом, не начинающие новый пункт
                    while (i + 1 < lines.size && lines[i + 1].isNotBlank() && !listItem.containsMatchIn(lines[i + 1]) &&
                        (lines[i + 1].startsWith("  ") || lines[i + 1].startsWith("\t"))
                    ) {
                        i++
                        item.append(' ').append(lines[i].trim())
                    }
                    blocks += Block(BlockKind.LIST_ITEM, item.toString(), lineStart = start + 1, lineEnd = i + 1)
                }
                line.isBlank() -> flushParagraph()
                else -> {
                    if (paragraph.isEmpty()) paragraphStart = i
                    paragraph += line
                }
            }
            i++
        }
        flushParagraph()
        val title = blocks.firstOrNull { it.kind == BlockKind.HEADING && it.level == 1 }?.text
        return ParsedDocument(title, blocks)
    }

    /** Простой текст: абзацы разделены пустыми строками. */
    fun parsePlain(text: String): ParsedDocument {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val blocks = ArrayList<Block>()
        var start = -1
        for (i in lines.indices) {
            if (lines[i].isBlank()) {
                if (start >= 0) {
                    blocks += Block(BlockKind.PARAGRAPH, lines.subList(start, i).joinToString("\n").trim(), lineStart = start + 1, lineEnd = i)
                    start = -1
                }
            } else if (start < 0) start = i
        }
        if (start >= 0) blocks += Block(BlockKind.PARAGRAPH, lines.subList(start, lines.size).joinToString("\n").trim(), lineStart = start + 1, lineEnd = lines.size)
        return ParsedDocument(null, blocks)
    }
}
