package dev.tribeknows.plugin.core

import kotlin.test.Test
import kotlin.test.assertEquals

class SseParserTest {
    private fun parse(text: String): List<String> = buildList {
        SseParser.parse(text.reader().buffered()) { add(it) }
    }

    @Test
    fun `splits events by blank line`() {
        assertEquals(listOf("""{"a":1}""", """{"b":2}"""), parse("data: {\"a\":1}\n\ndata: {\"b\":2}\n\n"))
    }

    @Test
    fun `joins multi line data and ignores comments and other fields`() {
        assertEquals(listOf("one\ntwo"), parse(": ping\nevent: x\ndata: one\ndata: two\nid: 5\n\n"))
    }

    @Test
    fun `handles crlf and data without space`() {
        assertEquals(listOf("x", "y"), parse("data:x\r\n\r\ndata: y\r\n\r\n"))
    }

    @Test
    fun `drops unterminated trailing event`() {
        assertEquals(listOf("full"), parse("data: full\n\ndata: half"))
    }
}
