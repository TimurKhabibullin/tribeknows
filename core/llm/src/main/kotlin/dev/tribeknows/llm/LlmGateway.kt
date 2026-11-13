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

    /** Проверка подключения: короткий запрос к модели. Исключений не бросает. */
    suspend fun test(model: ModelSettings, apiKey: String?): ProviderTestResponse
}

data class LlmRequest(
    val model: ModelSettings,
    val apiKey: String?,
    val messages: List<ChatMessage>,
    val system: String? = null,
)

sealed interface LlmEvent {
    data class Delta(val text: String) : LlmEvent
    data class Done(val usage: TokenUsage?, val model: String?) : LlmEvent
}

class LlmException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
