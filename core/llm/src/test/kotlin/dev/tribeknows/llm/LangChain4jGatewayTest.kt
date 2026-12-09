package dev.tribeknows.llm

import com.sun.net.httpserver.HttpServer
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderKind
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Проверяет шлюз на поддельном OpenAI-совместимом сервере: без ключей и без сети. */
class LangChain4jGatewayTest {
    private val gateway = LangChain4jGateway(Duration.ofSeconds(10))
    private var server: HttpServer? = null
    @Volatile private var lastBody: String = ""

    @AfterTest
    fun stop() {
        server?.stop(0)
    }

    private fun startServer(
        status: Int = 200,
        chunks: List<String> = listOf("При", "вет", "!"),
        // Готовые JSON-куски потока вместо текстовых: для вызовов инструментов
        raw: ((body: String) -> List<String>)? = null,
    ): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/v1/chat/completions") { ex ->
            lastBody = ex.requestBody.readBytes().decodeToString()
            if (status != 200) {
                val body = """{"error":{"message":"bad key","type":"invalid_request_error"}}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(status, body.size.toLong())
                ex.responseBody.use { it.write(body) }
                return@createContext
            }
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { out ->
                fun send(json: String) {
                    out.write("data: $json\n\n".toByteArray())
                    out.flush()
                }
                val lines = raw?.invoke(lastBody) ?: chunks.map { c ->
                    """{"id":"1","object":"chat.completion.chunk","model":"fake","choices":[{"index":0,"delta":{"content":"$c"}}]}"""
                }
                lines.forEach(::send)
                if (raw == null) {
                    send("""{"id":"1","object":"chat.completion.chunk","model":"fake","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""")
                }
                send("""{"id":"1","object":"chat.completion.chunk","model":"fake","choices":[],"usage":{"prompt_tokens":7,"completion_tokens":3,"total_tokens":10}}""")
                out.write("data: [DONE]\n\n".toByteArray())
            }
        }
        s.start()
        server = s
        return "http://127.0.0.1:${s.address.port}/v1"
    }

    private fun settings(baseUrl: String) = ModelSettings(ProviderKind.OPENAI_COMPATIBLE, "fake", baseUrl)
    private val hello = listOf(ChatMessage(ChatRole.USER, "Привет"))

    @Test
    fun `streams deltas and finishes with usage`() = runBlocking {
        val url = startServer()
        val events = gateway.chatStream(LlmRequest(settings(url), null, hello, system = "Ты помощник")).toList()

        val text = events.filterIsInstance<LlmEvent.Delta>().joinToString("") { it.text }
        assertEquals("Привет!", text)
        val done = assertIs<LlmEvent.Done>(events.last())
        assertEquals(7, done.usage?.inputTokens)
        assertEquals(3, done.usage?.outputTokens)
        assertTrue("Ты помощник" in lastBody, "системное сообщение должно уйти провайдеру")
        assertTrue("\"stream\"" in lastBody)
    }

    @Test
    fun `provider error becomes LlmException`() {
        val url = startServer(status = 401)
        val e = assertFailsWith<LlmException> {
            runBlocking { gateway.chatStream(LlmRequest(settings(url), "wrong", hello)).toList() }
        }
        assertTrue(e.message!!.isNotBlank())
    }

    @Test
    fun `test reports success and failure`() = runBlocking {
        val url = startServer()
        val ok = gateway.test(settings(url), null)
        assertTrue(ok.ok, ok.message)

        server?.stop(0)
        val failed = gateway.test(settings(url), null)
        assertFalse(failed.ok)
    }

    private fun toolCallChunks(name: String, argParts: List<String>): List<String> {
        val first = """{"id":"1","object":"chat.completion.chunk","model":"fake","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_7","type":"function","function":{"name":"$name","arguments":""}}]}}]}"""
        val parts = argParts.map { a ->
            val escaped = a.replace("\\", "\\\\").replace("\"", "\\\"")
            """{"id":"1","object":"chat.completion.chunk","model":"fake","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"$escaped"}}]}}]}"""
        }
        val finish = """{"id":"1","object":"chat.completion.chunk","model":"fake","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}"""
        return listOf(first) + parts + finish
    }

    private val readFile = LlmTool(
        "read_file",
        "Reads a file of the service",
        listOf(LlmToolParam("path", "Path from the service root"), LlmToolParam("from_line", "First line", LlmToolParam.Type.INTEGER, required = false)),
    )

    @Test
    fun `tool calls are sent with their schema and come back assembled`() = runBlocking {
        val url = startServer(raw = { toolCallChunks("read_file", listOf("{\"path\":", "\"src/A.java\"}")) })
        val events = gateway.chatStream(LlmRequest(settings(url), null, hello, tools = listOf(readFile))).toList()

        val calls = assertIs<LlmEvent.ToolCalls>(events.single { it is LlmEvent.ToolCalls }).calls
        assertEquals(listOf(LlmToolCall("call_7", "read_file", """{"path":"src/A.java"}""")), calls)
        assertIs<LlmEvent.Done>(events.last())
        assertTrue("\"read_file\"" in lastBody && "\"from_line\"" in lastBody, lastBody)
        assertTrue(Regex(""""required"\s*:\s*\[\s*"path"\s*]""").containsMatchIn(lastBody), "необязательный параметр не должен попасть в required: $lastBody")
    }

    @Test
    fun `agent steps go to the provider as tool messages`() = runBlocking {
        val url = startServer()
        val call = LlmToolCall("call_7", "read_file", """{"path":"src/A.java"}""")
        val steps = listOf(
            LlmStep.Assistant("", listOf(call)),
            LlmStep.ToolResult(call, "class A {}"),
            LlmStep.User("Ошибки IDE: нет"),
        )
        gateway.chatStream(LlmRequest(settings(url), null, hello, tools = listOf(readFile), steps = steps)).toList()

        assertTrue("\"tool_call_id\":\"call_7\"" in lastBody.replace(" ", ""), lastBody)
        assertTrue("class A {}" in lastBody)
        assertTrue("Ошибки IDE: нет" in lastBody)
    }

    @Test
    fun `a call written as text is recognised and not streamed as text`() = runBlocking {
        val call = """{\"name\": \"read_file\", \"arguments\": {\"path\": \"A.java\"}}"""
        val url = startServer(chunks = listOf("  ", call.substring(0, 10), call.substring(10)))
        val events = gateway.chatStream(LlmRequest(settings(url), null, hello, tools = listOf(readFile))).toList()

        assertTrue(events.none { it is LlmEvent.Delta }, events.toString())
        assertEquals("read_file", assertIs<LlmEvent.ToolCalls>(events.single { it is LlmEvent.ToolCalls }).calls.single().name)
    }

    @Test
    fun `text held back before a real tool call is not lost`() = runBlocking {
        val text = """{"id":"1","object":"chat.completion.chunk","model":"fake","choices":[{"index":0,"delta":{"content":"`A` нужно прочитать"}}]}"""
        val url = startServer(raw = { listOf(text) + toolCallChunks("read_file", listOf("{\"path\":\"A.java\"}")) })
        val events = gateway.chatStream(LlmRequest(settings(url), null, hello, tools = listOf(readFile))).toList()

        assertEquals("`A` нужно прочитать", events.filterIsInstance<LlmEvent.Delta>().joinToString("") { it.text })
        assertEquals("read_file", assertIs<LlmEvent.ToolCalls>(events.single { it is LlmEvent.ToolCalls }).calls.single().name)
    }

    @Test
    fun `with tools an ordinary answer is still streamed`() = runBlocking {
        val url = startServer()
        val events = gateway.chatStream(LlmRequest(settings(url), null, hello, tools = listOf(readFile))).toList()
        assertEquals("Привет!", events.filterIsInstance<LlmEvent.Delta>().joinToString("") { it.text })
        assertTrue(events.none { it is LlmEvent.ToolCalls })
    }

    @Test
    fun `test reports tool support`() = runBlocking {
        val url = startServer(raw = { body ->
            if ("current_time" in body) toolCallChunks("current_time", listOf("{\"timezone\":\"UTC\"}"))
            else listOf("""{"id":"1","object":"chat.completion.chunk","model":"fake","choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}]}""")
        })
        val result = gateway.test(settings(url), null)
        assertTrue(result.ok, result.message)
        assertEquals(true, result.toolCalling)
    }

    @Test
    fun `test reports a model that answers with text instead of calling the tool`() = runBlocking {
        val url = startServer()
        val result = gateway.test(settings(url), null)
        assertTrue(result.ok)
        assertEquals(false, result.toolCalling)
    }

    @Test
    fun `cloud provider without key fails before any request`() {
        val e = assertFailsWith<LlmException> {
            runBlocking {
                gateway.chatStream(LlmRequest(ModelSettings(ProviderKind.ANTHROPIC, "claude-sonnet-5-5"), null, hello)).toList()
            }
        }
        assertTrue("ключ" in e.message!!)
    }

    @Test
    fun `openai compatible provider requires base url`() {
        assertFailsWith<LlmException> {
            runBlocking {
                gateway.chatStream(LlmRequest(ModelSettings(ProviderKind.OPENAI_COMPATIBLE, "m"), null, hello)).toList()
            }
        }
    }
}
