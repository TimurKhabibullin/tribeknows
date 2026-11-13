package dev.tribeknows.engine

import dev.tribeknows.llm.LlmEvent
import dev.tribeknows.llm.LlmException
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.llm.LlmRequest
import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderTestResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Диалог с моделью. На этапе 0 — без поиска по базе знаний:
 * вопрос уходит выбранной модели как есть.
 */
class ChatService(
    private val settings: SettingsStore,
    private val secrets: SecretStore,
    private val gateway: LlmGateway,
) {
    /** Ошибки не бросаются наружу, а приходят последним событием [ChatEvent.Error]. */
    fun chat(request: ChatRequest): Flow<ChatEvent> = flow {
        val model = settings.get().forRole(request.role)
        if (model == null) {
            emit(ChatEvent.Error("Модель не выбрана. Откройте Settings → Tools → TribeKnows и укажите провайдера и модель."))
            return@flow
        }
        if (request.messages.isEmpty()) {
            emit(ChatEvent.Error("Пустой запрос"))
            return@flow
        }
        try {
            gateway.chatStream(LlmRequest(model, secrets.apiKey(model.provider), request.messages, SYSTEM_PROMPT))
                .collect { event ->
                    when (event) {
                        is LlmEvent.Delta -> emit(ChatEvent.Delta(event.text))
                        is LlmEvent.Done -> emit(ChatEvent.Done(event.usage, event.model))
                    }
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmException) {
            emit(ChatEvent.Error(e.message ?: "Ошибка модели"))
        }
    }

    /** [apiKey] позволяет проверить ещё не сохранённый ключ; он нигде не запоминается. */
    suspend fun testProvider(model: ModelSettings, apiKey: String? = null): ProviderTestResponse =
        gateway.test(model, apiKey?.takeIf { it.isNotBlank() } ?: secrets.apiKey(model.provider))

    companion object {
        const val SYSTEM_PROMPT =
            "Ты TribeKnows — помощник разработчика внутри IntelliJ IDEA. " +
                "Отвечай кратко и по делу, на языке вопроса. Код оформляй блоками Markdown."
    }
}
