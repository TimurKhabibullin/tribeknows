package dev.tribeknows.llm

import dev.langchain4j.agent.tool.ToolExecutionRequest
import dev.langchain4j.agent.tool.ToolSpecification
import dev.langchain4j.data.message.AiMessage
import dev.langchain4j.data.message.ToolExecutionResultMessage
import dev.langchain4j.data.message.SystemMessage
import dev.langchain4j.data.message.UserMessage
import dev.langchain4j.model.anthropic.AnthropicStreamingChatModel
import dev.langchain4j.model.chat.StreamingChatModel
import dev.langchain4j.model.chat.request.json.JsonObjectSchema
import dev.langchain4j.model.chat.response.ChatResponse
import dev.langchain4j.model.chat.response.PartialResponse
import dev.langchain4j.model.chat.response.PartialResponseContext
import dev.langchain4j.model.chat.response.PartialThinking
import dev.langchain4j.model.chat.response.PartialThinkingContext
import dev.langchain4j.model.chat.response.PartialToolCall
import dev.langchain4j.model.chat.response.PartialToolCallContext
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
        // С инструментами начало ответа придерживается, пока не ясно, что это не вызов, написанный текстом
        val toolNames = request.tools.map { it.name }.toSet()
        val held = StringBuilder()
        var holding = toolNames.isNotEmpty()

        // Ручка запроса приходит с первым кусочком ответа любого вида: текста, вызова или рассуждения.
        // Если сбор уже отменён, запрос к провайдеру останавливается сразу — иначе он идёт до конца и оплачивается
        fun attach(h: StreamingHandle) {
            handle.set(h)
            if (isClosedForSend) h.cancel()
        }

        val handler = object : StreamingChatResponseHandler {
            override fun onPartialToolCall(partial: PartialToolCall, context: PartialToolCallContext) = attach(context.streamingHandle())

            override fun onPartialThinking(partial: PartialThinking, context: PartialThinkingContext) = attach(context.streamingHandle())

            override fun onPartialResponse(partial: PartialResponse, context: PartialResponseContext) {
                attach(context.streamingHandle())
                var text = partial.text()
                if (holding && !text.isNullOrEmpty()) {
                    held.append(text)
                    if (TextToolCalls.mayStart(held.toString())) return
                    holding = false
                    text = held.toString()
                    held.clear()
                }
                if (!text.isNullOrEmpty()) {
                    // Получатель закрыт — значит, сбор отменён: останавливаем запрос к провайдеру
                    if (trySendBlocking(LlmEvent.Delta(text)).isFailure) context.streamingHandle().cancel()
                }
            }

            override fun onCompleteResponse(response: ChatResponse) {
                val requests = response.aiMessage()?.toolExecutionRequests().orEmpty()
                if (requests.isNotEmpty()) {
                    // Придержанное начало ответа — обычный текст рядом с настоящими вызовами
                    if (held.isNotEmpty()) trySendBlocking(LlmEvent.Delta(held.toString()))
                    // Ollama и часть OpenAI-совместимых серверов не дают вызовам id: без него результат не связать с вызовом
                    val calls = requests.mapIndexed { i, r ->
                        LlmToolCall(r.id()?.takeIf { it.isNotBlank() } ?: "call_$i", r.name(), r.arguments()?.takeIf { it.isNotBlank() } ?: "{}")
                    }
                    trySendBlocking(LlmEvent.ToolCalls(calls))
                } else if (held.isNotEmpty()) {
                    val calls = TextToolCalls.parse(held.toString(), toolNames)
                    trySendBlocking(if (calls != null) LlmEvent.ToolCalls(calls) else LlmEvent.Delta(held.toString()))
                }
                val usage = response.tokenUsage()?.let { TokenUsage(it.inputTokenCount(), it.outputTokenCount()) }
                trySendBlocking(LlmEvent.Done(usage, response.modelName() ?: request.model.model))
                close()
            }

            override fun onError(error: Throwable) {
                close(LlmException(describe(error, request.model), error))
            }
        }

        try {
            val lcRequest = LcRequest.builder().messages(toLcMessages(request))
                .apply { if (request.tools.isNotEmpty()) toolSpecifications(request.tools.map(::toSpecification)) }
                .build()
            model.chat(lcRequest, handler)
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
            withTimeout(ANSWER_PROBE_MS) {
                chatStream(request).collect { gotAnything = true }
            }
            val ms = (System.nanoTime() - started) / 1_000_000
            if (!gotAnything) return ProviderTestResponse(false, "Модель не вернула ответ", ms)
            // Вся проверка укладывается в TEST_BUDGET_MS: плагин ждёт ответа 45 секунд
            val left = TEST_BUDGET_MS - ms
            if (left < MIN_TOOL_PROBE_MS) return ProviderTestResponse(true, "Подключение работает; умеет ли модель вызывать инструменты, проверить не успели — нажмите ещё раз", ms)
            val tools = callsTools(model, apiKey, left)
            val toolsText = if (tools) "вызывает инструменты" else "не вызывает инструменты: для агента в чате выберите другую модель генерации"
            ProviderTestResponse(true, "Подключение работает, модель $toolsText", ms, tools)
        } catch (e: CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) {
                ProviderTestResponse(false, "Нет ответа за 30 секунд")
            } else throw e
        } catch (e: Exception) {
            ProviderTestResponse(false, e.message ?: e.javaClass.simpleName)
        }
    }

    /** Просит модель вызвать простой инструмент. Модель без поддержки инструментов отвечает текстом или ошибкой. */
    private suspend fun callsTools(model: ModelSettings, apiKey: String?, timeoutMs: Long): Boolean = try {
        val probe = LlmRequest(
            model.copy(maxOutputTokens = 256),
            apiKey,
            listOf(ChatMessage(ChatRole.USER, "What time is it in UTC? Use the tool.")),
            tools = listOf(LlmTool("current_time", "Returns the current time", listOf(LlmToolParam("timezone", "Time zone, for example UTC")))),
        )
        var called = false
        withTimeout(timeoutMs) {
            chatStream(probe).collect { if (it is LlmEvent.ToolCalls) called = it.calls.any { c -> c.name == "current_time" } }
        }
        called
    } catch (e: CancellationException) {
        if (e is kotlinx.coroutines.TimeoutCancellationException) false else throw e
    } catch (_: Exception) {
        false
    }

    private fun toSpecification(tool: LlmTool): ToolSpecification {
        val schema = JsonObjectSchema.builder()
        for (p in tool.params) {
            when (p.type) {
                LlmToolParam.Type.STRING -> schema.addStringProperty(p.name, p.description)
                LlmToolParam.Type.INTEGER -> schema.addIntegerProperty(p.name, p.description)
                LlmToolParam.Type.BOOLEAN -> schema.addBooleanProperty(p.name, p.description)
            }
        }
        schema.required(tool.params.filter { it.required }.map { it.name })
        return ToolSpecification.builder().name(tool.name).description(tool.description).parameters(schema.build()).build()
    }

    private fun toLcRequest(call: LlmToolCall): ToolExecutionRequest =
        ToolExecutionRequest.builder().id(call.id).name(call.name).arguments(call.arguments).build()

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
        for (step in request.steps) {
            add(
                when (step) {
                    is LlmStep.User -> UserMessage.from(step.text)
                    is LlmStep.ToolResult -> ToolExecutionResultMessage.from(step.call.id, step.call.name, step.text)
                    is LlmStep.Assistant -> when {
                        step.calls.isEmpty() -> AiMessage.from(step.text)
                        // Пустой текст рядом с вызовами часть провайдеров отвергает
                        step.text.isBlank() -> AiMessage.from(step.calls.map(::toLcRequest))
                        else -> AiMessage.from(step.text, step.calls.map(::toLcRequest))
                    }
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

        private const val ANSWER_PROBE_MS = 30_000L
        private const val TEST_BUDGET_MS = 40_000L
        private const val MIN_TOOL_PROBE_MS = 5_000L

        fun displayName(kind: ProviderKind): String = when (kind) {
            ProviderKind.ANTHROPIC -> "Anthropic"
            ProviderKind.OPENAI -> "OpenAI"
            ProviderKind.GEMINI -> "Google Gemini"
            ProviderKind.OLLAMA -> "Ollama"
            ProviderKind.OPENAI_COMPATIBLE -> "OpenAI-совместимый сервер"
        }
    }
}
