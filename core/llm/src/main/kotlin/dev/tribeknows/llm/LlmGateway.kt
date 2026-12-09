package dev.tribeknows.llm

import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderTestResponse
import dev.tribeknows.protocol.TokenUsage
import kotlinx.coroutines.flow.Flow

/**
 * Единственная точка доступа к языковым моделям.
 * Остальной код не знает, какая библиотека стоит за этим интерфейсом.
 */
interface LlmGateway {
    /**
     * Потоковый ответ модели. Поток завершается событием [LlmEvent.Done]
     * либо исключением [LlmException]. Отмена сбора останавливает запрос к провайдеру.
     */
    fun chatStream(request: LlmRequest): Flow<LlmEvent>

    /** Проверка подключения: короткий запрос к модели и, если он прошёл, проверка вызова инструмента. Исключений не бросает. */
    suspend fun test(model: ModelSettings, apiKey: String?): ProviderTestResponse
}

data class LlmRequest(
    val model: ModelSettings,
    val apiKey: String?,
    val messages: List<ChatMessage>,
    val system: String? = null,
    /** Инструменты, которые модель может вызвать. Пусто — обычный ответ текстом. */
    val tools: List<LlmTool> = emptyList(),
    /** Ход работы агента после [messages]: ответы модели с вызовами инструментов и их результаты. */
    val steps: List<LlmStep> = emptyList(),
)

sealed interface LlmEvent {
    data class Delta(val text: String) : LlmEvent
    /** Модель просит вызвать инструменты; приходит перед [Done]. */
    data class ToolCalls(val calls: List<LlmToolCall>) : LlmEvent
    data class Done(val usage: TokenUsage?, val model: String?) : LlmEvent
}

/** Инструмент для модели: имя, назначение и плоский список параметров. */
data class LlmTool(
    val name: String,
    val description: String,
    val params: List<LlmToolParam> = emptyList(),
)

data class LlmToolParam(
    val name: String,
    val description: String,
    val type: Type = Type.STRING,
    val required: Boolean = true,
) {
    enum class Type { STRING, INTEGER, BOOLEAN }
}

/** Вызов инструмента: [arguments] — JSON-объект в том виде, как его написала модель. */
data class LlmToolCall(val id: String, val name: String, val arguments: String)

sealed interface LlmStep {
    /** Ответ модели: текст и вызовы инструментов. */
    data class Assistant(val text: String, val calls: List<LlmToolCall>) : LlmStep
    /** Результат вызова инструмента. */
    data class ToolResult(val call: LlmToolCall, val text: String) : LlmStep
    /** Сообщение пользователя посреди работы, например ошибки IDE после применения. */
    data class User(val text: String) : LlmStep
}

class LlmException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
