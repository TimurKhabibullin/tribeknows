package dev.tribeknows.engine

import dev.tribeknows.engine.answer.Prompts
import dev.tribeknows.llm.LlmEvent
import dev.tribeknows.llm.LlmException
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.llm.LlmRequest
import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.ModelRole
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.ProviderTestResponse
import dev.tribeknows.protocol.Settings
import dev.tribeknows.protocol.TokenUsage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

class EngineTest {
    private val paths = TribePaths(Files.createTempDirectory("tribe-test"))
    private val model = ModelSettings(ProviderKind.OLLAMA, "qwen3", temperature = 0.2)
    private val ask = ChatRequest(listOf(ChatMessage(ChatRole.USER, "вопрос")))

    private class FakeGateway(val fail: Boolean = false) : LlmGateway {
        var last: LlmRequest? = null
        override fun chatStream(request: LlmRequest): Flow<LlmEvent> = flow {
            last = request
            emit(LlmEvent.Delta("от"))
            if (fail) throw LlmException("провайдер недоступен")
            emit(LlmEvent.Delta("вет"))
            emit(LlmEvent.Done(TokenUsage(1, 2), request.model.model))
        }
        override suspend fun test(model: ModelSettings, apiKey: String?) = ProviderTestResponse(true, "ok")
    }

    @Test
    fun `settings survive restart and keep no secrets`() {
        SettingsStore(paths).put(Settings(chat = model))
        assertEquals(model, SettingsStore(paths).get().chat)
        assertFalse("apiKey" in Files.readString(paths.configFile))
    }

    @Test
    fun `missing config gives empty settings`() {
        assertNull(SettingsStore(paths).get().chat)
    }

    @Test
    fun `unconfigured role falls back to chat model`() {
        val s = Settings(chat = model)
        assertEquals(model, s.forRole(ModelRole.CODEGEN))
        assertEquals(model, s.forRole(ModelRole.ANALYSIS))
    }

    @Test
    fun `secrets prefer explicit key then environment and can be cleared`() {
        val store = SecretStore(env = { if (it == "GOOGLE_API_KEY") "from-env" else null })
        assertEquals("from-env", store.apiKey(ProviderKind.GEMINI))
        store.update(mapOf(ProviderKind.GEMINI to " explicit "))
        assertEquals("explicit", store.apiKey(ProviderKind.GEMINI))
        store.update(mapOf(ProviderKind.GEMINI to ""))
        assertEquals("from-env", store.apiKey(ProviderKind.GEMINI))
        assertNull(store.apiKey(ProviderKind.ANTHROPIC))
    }

    @Test
    fun `chat streams answer with the key of the selected provider`() = runTest {
        val settings = SettingsStore(paths).apply { put(Settings(chat = model.copy(provider = ProviderKind.OPENAI))) }
        val secrets = SecretStore { null }.apply { update(mapOf(ProviderKind.OPENAI to "k1", ProviderKind.GEMINI to "k2")) }
        val gateway = FakeGateway()

        val events = ChatService(settings, secrets, gateway).chat(ask).toList()

        assertEquals(listOf("от", "вет"), events.filterIsInstance<ChatEvent.Delta>().map { it.text })
        assertIs<ChatEvent.Done>(events.last())
        assertEquals("k1", gateway.last?.apiKey)
    }

    @Test
    fun `chat without configured model explains what to do`() = runTest {
        val events = ChatService(SettingsStore(paths), SecretStore { null }, FakeGateway()).chat(ask).toList()
        assertIs<ChatEvent.Error>(events.single())
    }

    @Test
    fun `provider failure arrives as the last event`() = runTest {
        val settings = SettingsStore(paths).apply { put(Settings(chat = model)) }
        val events = ChatService(settings, SecretStore { null }, FakeGateway(fail = true)).chat(ask).toList()
        assertEquals("провайдер недоступен", assertIs<ChatEvent.Error>(events.last()).message)
    }
}
