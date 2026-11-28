package dev.tribeknows.llm

import dev.langchain4j.data.message.AiMessage
import dev.langchain4j.data.message.SystemMessage
import dev.langchain4j.data.message.UserMessage
import dev.langchain4j.model.anthropic.AnthropicStreamingChatModel
import dev.langchain4j.model.chat.StreamingChatModel
import dev.langchain4j.model.chat.response.ChatResponse
import dev.langchain4j.model.chat.response.PartialResponse
import dev.langchain4j.model.chat.response.PartialResponseContext
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler
import dev.langchain4j.model.chat.response.StreamingHandle
import dev.langchain4j.model.googleai.GoogleAiGeminiStreamingChatModel
import dev.langchain4j.model.ollama.OllamaStreamingChatModel
import dev.langchain4j.model.openai.OpenAiStreamingChatModel
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.ProviderTestResponse
import dev.tribeknows.protocol.TokenUsage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withTimeout
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import dev.langchain4j.data.message.ChatMessage as LcMessage
import dev.langchain4j.model.chat.request.ChatRequest as LcRequest

/** Реализация [LlmGateway] на LangChain4j. Единственное место, где используется эта библиотека. */
class LangChain4jGateway(
    private val requestTimeout: Duration = Duration.ofMinutes(5),
) : LlmGateway {

    override fun chatStream(request: LlmRequest): Flow<LlmEvent> = callbackFlow {
        val model = buildModel(request.model, request.apiKey)
        val handle = AtomicReference<StreamingHandle?>()

        val handler = object : StreamingChatResponseHandler {
            override fun onPartialResponse(partial: PartialResponse, context: PartialResponseContext) {
                handle.set(context.streamingHandle())
                val text = partial.text()
                if (!text.isNullOrEmpty()) {
                    // Получатель закрыт — значит, сбор отменён: останавливаем запрос к провайдеру
                    if (trySendBlocking(LlmEvent.Delta(text)).isFailure) context.streamingHandle().cancel()
                }
            }

            override fun onCompleteResponse(response: ChatResponse) {
                val usage = response.tokenUsage()?.let { TokenUsage(it.inputTokenCount(), it.outputTokenCount()) }
                trySendBlocking(LlmEvent.Done(usage, response.modelName() ?: request.model.model))
                close()
            }

            override fun onError(error: Throwable) {
                close(LlmException(describe(error, request.model), error))
            }
        }

        try {
            model.chat(LcRequest.builder().messages(toLcMessages(request)).build(), handler)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            close(LlmException(describe(e, request.model), e))
        }

        awaitClose { handle.get()?.cancel() }
    }.buffer(256).flowOn(Dispatchers.IO)

    override suspend fun test(model: ModelSettings, apiKey: String?): ProviderTestResponse {
        val started = System.nanoTime()
        return try {
            val probe = model.copy(maxOutputTokens = 64)
            val request = LlmRequest(probe, apiKey, listOf(ChatMessage(ChatRole.USER, "Reply with the single word: ok")))
            var gotAnything = false
            withTimeout(30_000) {
                chatStream(request).collect { gotAnything = true }
            }
            val ms = (System.nanoTime() - started) / 1_000_000
            if (gotAnything) ProviderTestResponse(true, "Подключение работает", ms)
            else ProviderTestResponse(false, "Модель не вернула ответ", ms)
        } catch (e: CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) {
                ProviderTestResponse(false, "Нет ответа за 30 секунд")
            } else throw e
        } catch (e: Exception) {
            ProviderTestResponse(false, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun toLcMessages(request: LlmRequest): List<LcMessage> = buildList {
        request.system?.takeIf { it.isNotBlank() }?.let { add(SystemMessage.from(it)) }
        for (m in request.messages) {
            add(
                when (m.role) {
                    ChatRole.USER -> UserMessage.from(m.text)
                    ChatRole.ASSISTANT -> AiMessage.from(m.text)
                }
            )
        }
    }

    private fun buildModel(s: ModelSettings, apiKey: String?): StreamingChatModel {
        if (s.model.isBlank()) throw LlmException("Не указано имя модели")
        val key = apiKey?.takeIf { it.isNotBlank() }
        fun requireKey(): String =
            key ?: throw LlmException("Не задан ключ API для провайдера ${displayName(s.provider)}")

        val baseUrl = s.baseUrl?.trim()?.takeIf { it.isNotEmpty() }
        return when (s.provider) {
            ProviderKind.ANTHROPIC -> AnthropicStreamingChatModel.builder()
                .apiKey(requireKey())
                .modelName(s.model)
                .maxTokens(s.maxOutputTokens ?: DEFAULT_MAX_OUTPUT_TOKENS)
                .timeout(requestTimeout)
                .apply { baseUrl?.let { baseUrl(it) } }
                .apply { s.temperature?.let { temperature(it) } }
                .build()

            ProviderKind.OPENAI -> OpenAiStreamingChatModel.builder()
                .apiKey(requireKey())
                .modelName(s.model)
                .timeout(requestTimeout)
                .apply { baseUrl?.let { baseUrl(it) } }
                .apply { s.temperature?.let { temperature(it) } }
                .apply { s.maxOutputTokens?.let { maxCompletionTokens(it) } }
                .build()

            ProviderKind.OPENAI_COMPATIBLE -> OpenAiStreamingChatModel.builder()
                .baseUrl(baseUrl ?: throw LlmException("Для OpenAI-совместимого провайдера нужно указать адрес API"))
                // Локальные серверы ключ обычно не проверяют, но библиотека требует непустое значение
                .apiKey(key ?: "not-needed")
                .modelName(s.model)
                .timeout(requestTimeout)
                .apply { s.temperature?.let { temperature(it) } }
                .apply { s.maxOutputTokens?.let { maxTokens(it) } }
                .build()

            ProviderKind.GEMINI -> GoogleAiGeminiStreamingChatModel.builder()
                .apiKey(requireKey())
                .modelName(s.model)
                .timeout(requestTimeout)
                .apply { baseUrl?.let { baseUrl(it) } }
                .apply { s.temperature?.let { temperature(it) } }
                .apply { s.maxOutputTokens?.let { maxOutputTokens(it) } }
                .build()

            ProviderKind.OLLAMA -> OllamaStreamingChatModel.builder()
                .baseUrl(baseUrl ?: DEFAULT_OLLAMA_URL)
                .modelName(s.model)
                .timeout(requestTimeout)
                .apply { s.temperature?.let { temperature(it) } }
                .apply { s.maxOutputTokens?.let { numPredict(it) } }
                // Без num_ctx Ollama обрезает запрос до своего умолчания (несколько тысяч токенов) без ошибки
                .numCtx(s.contextTokens ?: DEFAULT_OLLAMA_CONTEXT)
                .build()
        }
    }

    private fun describe(error: Throwable, s: ModelSettings): String {
        if (error is LlmException) return error.message ?: "Ошибка модели"
        val root = generateSequence(error) { it.cause }.last()
        val detail = (error.message ?: root.message ?: error.javaClass.simpleName).take(500)
        return when (root) {
            is java.net.ConnectException, is java.nio.channels.UnresolvedAddressException ->
                "Не удалось подключиться к ${displayName(s.provider)}" +
                    (s.baseUrl?.let { " ($it)" } ?: "") + ": $detail"
            is java.net.http.HttpTimeoutException -> "Провайдер ${displayName(s.provider)} не ответил вовремя"
            else -> "${displayName(s.provider)}: $detail"
        }
    }

    companion object {
        const val DEFAULT_OLLAMA_CONTEXT = 8192
        const val DEFAULT_OLLAMA_URL = "http://localhost:11434"
        const val DEFAULT_MAX_OUTPUT_TOKENS = 4096

        fun displayName(kind: ProviderKind): String = when (kind) {
            ProviderKind.ANTHROPIC -> "Anthropic"
            ProviderKind.OPENAI -> "OpenAI"
            ProviderKind.GEMINI -> "Google Gemini"
            ProviderKind.OLLAMA -> "Ollama"
            ProviderKind.OPENAI_COMPATIBLE -> "OpenAI-совместимый сервер"
        }
    }
}
