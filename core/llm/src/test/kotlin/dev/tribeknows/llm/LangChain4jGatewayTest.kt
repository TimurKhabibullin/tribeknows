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

    private fun startServer(status: Int = 200, chunks: List<String> = listOf("При", "вет", "!")): String {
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
                for (c in chunks) {
                    send("""{"id":"1","object":"chat.completion.chunk","model":"fake","choices":[{"index":0,"delta":{"content":"$c"}}]}""")
                }
                send("""{"id":"1","object":"chat.completion.chunk","model":"fake","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""")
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
