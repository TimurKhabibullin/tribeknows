package dev.tribeknows.engine.ingest

import dev.tribeknows.protocol.SourceFormat
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DocumentParserTest {
    private val dir = Path.of(System.getProperty("tribe.testdata"), "formats")

    private fun parse(name: String): ParsedDocument = DocumentParser.parse(dir.resolve(name)).also { doc ->
        println("== $name: title=${doc.title}")
        doc.blocks.forEach { println("  ${it.kind} l=${it.level} p=${it.page} lines=${it.lineStart}-${it.lineEnd}: ${it.text.replace("\n", "⏎").take(90)}") }
    }

    private fun ParsedDocument.headings() = blocks.filter { it.kind == BlockKind.HEADING }.map { it.text }
    private fun ParsedDocument.allText() = blocks.joinToString("\n") { it.text }

    /** HTML и всё, что из него получено, должно давать одну и ту же структуру. */
    private fun assertPaymentsDoc(doc: ParsedDocument, expectHeadings: Boolean = true) {
        val text = doc.allText()
        assertTrue("Возврат платежа выполняется через платёжный шлюз" in text, text)
        assertTrue("payments.refund-requested" in text)
        if (expectHeadings) assertEquals(listOf("Платёжный сервис", "Возвраты", "Топики Kafka", "Пример конфигурации"), doc.headings())
        assertFalse("Главная" in text, "навигация должна быть удалена")
        assertFalse("Example Corp" in text, "подвал должен быть удалён")
    }

    @Test
    fun html() {
        val doc = parse("sample.html")
        assertPaymentsDoc(doc)
        assertEquals("Платёжный сервис", doc.title)
        assertTrue(doc.blocks.any { it.kind == BlockKind.TABLE && "payments.refund-completed | Возврат выполнен" in it.text })
        assertTrue(doc.blocks.any { it.kind == BlockKind.CODE && "refund-timeout: 5d" in it.text })
        assertEquals(2, doc.blocks.count { it.kind == BlockKind.LIST_ITEM })
    }

    @Test
    fun mhtml() {
        val doc = parse("sample.mhtml")
        assertPaymentsDoc(doc)
        assertEquals("Платёжный сервис (MHTML)", doc.title)
    }

    @Test
    fun webarchive() {
        val doc = parse("sample.webarchive")
        // textutil сохраняет страницу без исходных тегов nav и footer — проверяем текст
        assertTrue("Возврат платежа выполняется через платёжный шлюз" in doc.allText())
        assertTrue("payments.refund-requested" in doc.allText())
    }

    @Test
    fun docx() {
        val doc = parse("notifications.docx")
        assertEquals("Сервис уведомлений", doc.title)
        assertEquals(listOf("Сервис уведомлений", "Каналы доставки", "Повторная отправка"), doc.headings())
        val table = doc.blocks.single { it.kind == BlockKind.TABLE }
        assertTrue("order.created | order-created.ftl" in table.text, table.text)
        assertTrue("notifications.dlq" in doc.allText())
    }

    @Test
    fun `pdf keeps page numbers`() {
        val doc = parse("oncall.pdf")
        assertEquals("Регламент дежурств", doc.title)
        val escalation = doc.blocks.first { "SEV-1" in it.text }
        assertEquals(2, escalation.page)
        assertEquals(1, doc.blocks.first { "15 минут" in it.text }.page)
    }

    @Test
    fun `markdown keeps lines and structure`() {
        val doc = parse("guide.md")
        assertEquals("Руководство по API", doc.title)
        assertEquals(listOf("Руководство по API", "Ошибки", "Пагинация"), doc.headings())
        assertFalse("platform-team" in doc.allText(), "YAML-заголовок не должен попадать в текст")
        val code = doc.blocks.single { it.kind == BlockKind.CODE }
        assertTrue(code.text.startsWith("```kotlin"))
        assertEquals(20, code.lineStart)
        assertEquals(3, doc.blocks.count { it.kind == BlockKind.LIST_ITEM })
        assertEquals(1, doc.blocks.count { it.kind == BlockKind.TABLE })
        assertEquals(12, doc.blocks.first { "400" in it.text }.lineStart)
    }

    @Test
    fun text() {
        val doc = parse("notes.txt")
        assertEquals(3, doc.blocks.size)
        assertEquals(3, doc.blocks[1].lineStart)
        assertEquals(SourceFormat.TEXT, DocumentParser.formatOf(dir.resolve("notes.txt")))
    }

    @Test
    fun `unsupported format is rejected`() {
        assertFailsWith<ParseException> { DocumentParser.parse(dir.resolve("x.xyz"), SourceFormat.UNKNOWN) }
    }
}
