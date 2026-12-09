package dev.tribeknows.llm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TextToolCallsTest {
    private val tools = setOf("read_file", "grep")

    @Test
    fun `plain json object as qwen writes it`() {
        val calls = TextToolCalls.parse("""{"name": "read_file", "arguments": {"path": "src/A.java"}}""", tools)
        assertEquals(listOf(LlmToolCall("call_0", "read_file", """{"path":"src/A.java"}""")), calls)
    }

    @Test
    fun `fenced, tagged, several per line and openai shaped`() {
        assertEquals("read_file", TextToolCalls.parse("```json\n{\"name\":\"read_file\",\"arguments\":{}}\n```", tools)?.single()?.name)
        assertEquals("grep", TextToolCalls.parse("<tool_call>\n{\"name\":\"grep\",\"parameters\":{\"text\":\"x\"}}\n</tool_call>", tools)?.single()?.name)
        val two = TextToolCalls.parse("{\"name\":\"grep\",\"arguments\":{}}\n{\"name\":\"read_file\",\"arguments\":{}}", tools)
        assertEquals(listOf("grep", "read_file"), two?.map { it.name })
        assertEquals(listOf("call_0", "call_1"), two?.map { it.id })
        val openAi = TextToolCalls.parse("""[{"type":"function","function":{"name":"grep","arguments":"{\"text\":\"x\"}"}}]""", tools)
        assertEquals("""{"text":"x"}""", openAi?.single()?.arguments)
    }

    @Test
    fun `ordinary answers and unknown tools are not calls`() {
        assertNull(TextToolCalls.parse("Класс A читает файл.", tools))
        assertNull(TextToolCalls.parse("""{"name": "delete_everything", "arguments": {}}""", tools))
        assertNull(TextToolCalls.parse("""{"id": 1, "title": "json from the answer"}""", tools))
        assertNull(TextToolCalls.parse("{ not json", tools))
    }

    @Test
    fun `holding decision`() {
        assertTrue(TextToolCalls.mayStart("  "))
        assertTrue(TextToolCalls.mayStart("{\"na"))
        assertTrue(TextToolCalls.mayStart("```"))
        assertFalse(TextToolCalls.mayStart("Сейчас"))
    }

    @Test
    fun `a call after a thinking block is still a call`() {
        assertTrue(TextToolCalls.mayStart("<thi"))
        assertTrue(TextToolCalls.mayStart("<think>долго думаю"))
        assertTrue(TextToolCalls.mayStart("<think>думаю</think>\n{\"na"))
        assertFalse(TextToolCalls.mayStart("<think>думаю</think>\nОтвет: класс A"))
        val calls = TextToolCalls.parse("<think>нужно прочитать файл</think>\n{\"name\":\"read_file\",\"arguments\":{\"path\":\"A.java\"}}", tools)
        assertEquals("read_file", calls?.single()?.name)
    }
}
