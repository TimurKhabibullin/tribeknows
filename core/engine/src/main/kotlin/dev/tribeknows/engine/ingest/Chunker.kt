package dev.tribeknows.engine.ingest

/** Фрагмент документа перед записью в индекс. */
data class Chunk(
    val ordinal: Int,
    val text: String,
    val headingPath: List<String>,
    val page: Int?,
    val lineStart: Int?,
    val lineEnd: Int?,
)

/**
 * Нарезка по структуре (FR-2.3): фрагмент собирается из целых элементов документа,
 * новый раздел начинает новый фрагмент, таблица и блок кода режутся только если не помещаются в предел.
 *
 * @param maxTokens жёсткий предел модели эмбеддингов на весь текст фрагмента вместе с префиксом
 * @param targetTokens желаемый размер
 */
class Chunker(
    private val countTokens: (String) -> Int,
    private val maxTokens: Int,
    private val targetTokens: Int = minOf(350, maxTokens),
    private val minSectionTokens: Int = 60,
) {
    fun chunk(doc: ParsedDocument, documentTitle: String): List<Chunk> {
        val result = ArrayList<Chunk>()
        val headings = arrayOfNulls<String>(7)
        val current = ArrayList<Block>()
        var currentTokens = 0
        var currentPath: List<String> = emptyList()

        fun headingPath(): List<String> = headings.drop(1).filterNotNull()

        fun budget(path: List<String>): Int = (maxTokens - countTokens(prefix(documentTitle, path)) - 2).coerceAtLeast(32)

        fun flush() {
            val content = current.filter { it.kind != BlockKind.HEADING }
            if (content.isNotEmpty()) result += build(result.size, current, currentPath)
            current.clear()
            currentTokens = 0
        }

        for (block in doc.blocks) {
            if (block.kind == BlockKind.HEADING) {
                if (currentTokens >= minSectionTokens || current.all { it.kind == BlockKind.HEADING } && current.isNotEmpty()) {
                    if (current.any { it.kind != BlockKind.HEADING }) flush()
                }
                val level = block.level.coerceIn(1, 6)
                headings[level] = block.text
                for (l in level + 1..6) headings[l] = null
                if (current.none { it.kind != BlockKind.HEADING }) {
                    current.clear()
                    currentTokens = 0
                    currentPath = headingPath()
                }
                current += block
                currentTokens += countTokens(block.text)
                // Во фрагмент попало несколько разделов: ссылка указывает на их общий родительский раздел
                currentPath = commonPrefix(currentPath, headingPath())
                continue
            }
            // Новая страница PDF начинает новый фрагмент: ссылка должна указывать точную страницу
            if (block.page != null && current.any { it.kind != BlockKind.HEADING && it.page != null && it.page != block.page }) {
                flush()
            }
            if (current.isEmpty()) currentPath = headingPath()
            val limit = budget(currentPath)
            val tokens = countTokens(block.text)
            if (tokens > limit) {
                // Элемент сам не помещается: отдельные фрагменты из его частей
                flush()
                currentPath = headingPath()
                for (piece in split(block, budget(currentPath))) {
                    result += build(result.size, listOf(piece), currentPath)
                }
                continue
            }
            if (currentTokens + tokens > minOf(targetTokens, limit) && current.any { it.kind != BlockKind.HEADING }) {
                flush()
                currentPath = headingPath()
            }
            if (current.isEmpty()) currentPath = headingPath()
            current += block
            currentTokens += tokens
        }
        flush()
        return result
    }

    private fun build(ordinal: Int, blocks: List<Block>, path: List<String>): Chunk {
        val text = blocks.joinToString("\n\n") { b ->
            when (b.kind) {
                BlockKind.HEADING -> "#".repeat(b.level.coerceIn(1, 6)) + " " + b.text
                else -> b.text
            }
        }
        return Chunk(
            ordinal = ordinal,
            text = text,
            headingPath = path,
            page = blocks.firstNotNullOfOrNull { it.page },
            lineStart = blocks.mapNotNull { it.lineStart }.minOrNull(),
            lineEnd = blocks.mapNotNull { it.lineEnd }.maxOrNull(),
        )
    }

    /** Делит большой элемент: таблицу — по строкам с повтором шапки, код — по строкам, текст — по предложениям. */
    private fun split(block: Block, limit: Int): List<Block> {
        val units: List<String>
        val header: String?
        val joiner: String
        when (block.kind) {
            BlockKind.TABLE -> {
                val rows = block.text.lines()
                header = rows.firstOrNull()
                units = rows.drop(1)
                joiner = "\n"
            }
            BlockKind.CODE -> {
                header = null
                units = block.text.lines()
                joiner = "\n"
            }
            else -> {
                header = null
                units = block.text.split(Regex("(?<=[.!?…])\\s+|\\n+")).filter { it.isNotBlank() }
                joiner = " "
            }
        }
        val pieces = ArrayList<Block>()
        val buf = ArrayList<String>()
        var tokens = header?.let { countTokens(it) } ?: 0
        val base = tokens
        val totalLines = block.text.lines().size
        var linesBefore = if (header != null) 1 else 0
        var pieceStartLine = linesBefore

        fun emit() {
            if (buf.isEmpty()) return
            val body = (listOfNotNull(header) + buf).joinToString(joiner)
            val lineStart = block.lineStart?.let { s -> if (block.kind == BlockKind.CODE || block.kind == BlockKind.TABLE) s + pieceStartLine else s }
            pieces += block.copy(text = body, lineStart = lineStart, lineEnd = if (lineStart != null && block.kind != BlockKind.PARAGRAPH) minOf((block.lineStart ?: 0) + linesBefore, (block.lineStart ?: 0) + totalLines) else block.lineEnd)
            buf.clear()
            tokens = base
            pieceStartLine = linesBefore
        }

        for (unit in units) {
            var piece = unit
            var t = countTokens(piece)
            // Одна строка или предложение длиннее предела — режем по символам
            while (t > limit - base) {
                val cut = (piece.length * (limit - base).toDouble() / t * 0.9).toInt().coerceAtLeast(1)
                emit()
                buf += piece.substring(0, cut)
                emit()
                piece = piece.substring(cut)
                t = countTokens(piece)
            }
            if (tokens + t > limit && buf.isNotEmpty()) emit()
            buf += piece
            tokens += t
            linesBefore++
        }
        emit()
        return pieces
    }

    private fun commonPrefix(a: List<String>, b: List<String>): List<String> =
        a.zip(b).takeWhile { (x, y) -> x == y }.map { it.first }

    companion object {
        /** Контекст фрагмента для поиска и эмбеддинга: «Документ › Раздел › Подраздел». */
        fun prefix(title: String, path: List<String>): String =
            (listOf(title) + path.filter { it != title }).joinToString(" › ")
    }
}
