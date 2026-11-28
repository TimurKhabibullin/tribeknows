package dev.tribeknows.engine.ingest

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChunkerTest {
    /** Токен — слово: так размеры в тесте легко посчитать. */
    private val words: (String) -> Int = { t -> t.split(Regex("\\s+")).count { it.isNotBlank() } }

    private fun para(n: Int, word: String = "слово") = Block(BlockKind.PARAGRAPH, List(n) { word }.joinToString(" "))
    private fun h(level: Int, text: String) = Block(BlockKind.HEADING, text, level)

    @Test
    fun `sections of normal size become separate chunks with exact paths`() {
        val doc = ParsedDocument("Гайд", listOf(
            h(1, "Гайд"), para(80, "введение"),
            h(2, "Установка"), para(90, "установка"),
            h(3, "Linux"), para(70, "linux"),
            h(2, "Настройка"), para(100, "настройка"),
        ))
        val chunks = Chunker(words, maxTokens = 300, targetTokens = 200).chunk(doc, "Гайд")
        assertEquals(
            listOf(listOf("Гайд"), listOf("Гайд", "Установка"), listOf("Гайд", "Установка", "Linux"), listOf("Гайд", "Настройка")),
            chunks.map { it.headingPath },
        )
        assertTrue(chunks[1].text.startsWith("## Установка"), "заголовок раздела входит в текст фрагмента")
    }

    @Test
    fun `small sections are merged and labelled by their common parent`() {
        val doc = ParsedDocument("Гайд", listOf(h(1, "Гайд"), h(2, "А"), para(10), h(2, "Б"), para(10), h(2, "В"), para(10)))
        val chunks = Chunker(words, maxTokens = 300).chunk(doc, "Гайд")
        assertEquals(1, chunks.size)
        assertEquals(listOf("Гайд"), chunks.single().headingPath)
    }

    @Test
    fun `chunks never exceed the model limit including the prefix`() {
        val doc = ParsedDocument("Очень длинное название документа", List(40) { para(37) })
        val max = 120
        val chunks = Chunker(words, maxTokens = max, targetTokens = 100).chunk(doc, "Очень длинное название документа")
        chunks.forEach { c ->
            val total = words(Chunker.prefix("Очень длинное название документа", c.headingPath)) + words(c.text)
            assertTrue(total <= max, "фрагмент ${c.ordinal}: $total токенов")
        }
        assertEquals(chunks.indices.toList(), chunks.map { it.ordinal })
    }

    @Test
    fun `small table and code stay whole, big table is split with its header repeated`() {
        val code = Block(BlockKind.CODE, (1..20).joinToString("\n") { "line $it" }, lineStart = 10, lineEnd = 29)
        val table = Block(BlockKind.TABLE, (listOf("| колонка | значение |") + (1..200).map { "| ключ$it | $it |" }).joinToString("\n"))
        val chunks = Chunker(words, maxTokens = 150, targetTokens = 100).chunk(ParsedDocument("T", listOf(code, table)), "T")
        val codeChunk = chunks.first()
        assertEquals(code.text, codeChunk.text)
        assertEquals(10, codeChunk.lineStart)
        val tableChunks = chunks.drop(1)
        assertTrue(tableChunks.size > 1)
        assertTrue(tableChunks.all { it.text.startsWith("| колонка | значение |") })
        assertEquals(200, tableChunks.sumOf { it.text.lines().size - 1 }, "ни одна строка таблицы не потеряна")
    }

    @Test
    fun `huge paragraph is split by sentences`() {
        val text = (1..60).joinToString(" ") { "Предложение номер $it про платежи." }
        val chunks = Chunker(words, maxTokens = 60).chunk(ParsedDocument(null, listOf(Block(BlockKind.PARAGRAPH, text))), "T")
        assertTrue(chunks.size > 4)
        assertTrue(chunks.all { it.text.endsWith(".") }, "разрез по границе предложения")
        assertEquals(text, chunks.joinToString(" ") { it.text })
    }
}
