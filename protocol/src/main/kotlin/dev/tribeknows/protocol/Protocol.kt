package dev.tribeknows.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Общие настройки JSON для ядра и плагина. */
val TribeJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    classDiscriminator = "type"
}

object ApiPaths {
    const val BASE = "/api/v1"
    const val HEALTH = "$BASE/health"
    const val PRESENCE = "$BASE/presence"
    const val SHUTDOWN = "$BASE/shutdown"
    const val SETTINGS = "$BASE/settings"
    const val SECRETS = "$BASE/secrets"
    const val PROVIDERS_TEST = "$BASE/providers/test"
    const val CHAT = "$BASE/chat"
}

/** Содержимое файла `~/.tribe/run/core.json`, по которому клиенты находят ядро. */
@Serializable
data class CoreDescriptor(
    val pid: Long,
    val port: Int,
    val token: String,
    val version: String,
    val startedAt: Long,
)

@Serializable
enum class CoreState { READY, BUSY }

@Serializable
data class HealthResponse(
    val version: String,
    val state: CoreState,
    val uptimeSeconds: Long,
)

@Serializable
enum class ProviderKind {
    ANTHROPIC,
    OPENAI,
    GEMINI,
    OLLAMA,
    OPENAI_COMPATIBLE;

    /** Локальным провайдерам ключ не обязателен, и данные не уходят наружу. */
    val isLocal: Boolean get() = this == OLLAMA || this == OPENAI_COMPATIBLE
}

/** Роли моделей из FR-9.2. Эмбеддинги добавятся на этапе 1. */
@Serializable
enum class ModelRole { CHAT, CODEGEN, ANALYSIS }

@Serializable
data class ModelSettings(
    val provider: ProviderKind,
    val model: String,
    /** Адрес API. Обязателен для OPENAI_COMPATIBLE, для остальных — необязательное переопределение. */
    val baseUrl: String? = null,
    val temperature: Double? = null,
    val maxOutputTokens: Int? = null,
    /**
     * Размер контекста модели в токенах. Для Ollama передаётся как `num_ctx`: без него Ollama
     * молча обрезает длинный запрос до своего умолчания. По нему же анализ сервиса делит работу на части.
     */
    val contextTokens: Int? = null,
)

/** Провайдер эмбеддингов (FR-9.3). LOCAL — встроенная модель ONNX, скачивается при первом запуске. */
@Serializable
enum class EmbeddingProviderKind { LOCAL, OLLAMA, OPENAI, GEMINI, OPENAI_COMPATIBLE }

@Serializable
data class EmbeddingSettings(
    val provider: EmbeddingProviderKind = EmbeddingProviderKind.LOCAL,
    /** Для LOCAL — имя встроенной модели, для остальных — имя модели у провайдера. */
    val model: String = DEFAULT_LOCAL_MODEL,
    val baseUrl: String? = null,
) {
    /** Идентификатор, который записывается в метаданные индекса. */
    val id: String get() = "${provider.name.lowercase()}:$model"

    companion object {
        const val DEFAULT_LOCAL_MODEL = "multilingual-e5-small"
    }
}

@Serializable
data class Settings(
    val chat: ModelSettings? = null,
    val codegen: ModelSettings? = null,
    val analysis: ModelSettings? = null,
    val embeddings: EmbeddingSettings = EmbeddingSettings(),
) {
    /** Модель для роли; если роль не настроена — используется модель чата. */
    fun forRole(role: ModelRole): ModelSettings? = when (role) {
        ModelRole.CHAT -> chat
        ModelRole.CODEGEN -> codegen ?: chat
        ModelRole.ANALYSIS -> analysis ?: chat
    }
}

/** Ключи API. Ядро хранит их только в памяти. Пустая строка удаляет ключ. */
@Serializable
data class SecretsRequest(val apiKeys: Map<ProviderKind, String>)

@Serializable
data class ProviderTestRequest(
    val model: ModelSettings,
    /** Ключ для проверки до сохранения. Если не задан — берётся ключ, уже известный ядру. */
    val apiKey: String? = null,
)

@Serializable
data class ProviderTestResponse(
    val ok: Boolean,
    val message: String,
    val latencyMs: Long? = null,
    /** Умеет ли модель вызывать инструменты: без этого агент в чате работает через конвейер генерации. null — не проверялось. */
    val toolCalling: Boolean? = null,
)

@Serializable
enum class ChatRole { USER, ASSISTANT }

@Serializable
data class ChatMessage(val role: ChatRole, val text: String)

@Serializable
data class ChatRequest(
    val messages: List<ChatMessage>,
    val role: ModelRole = ModelRole.CHAT,
    /** С проектом ответ строится по базе знаний со ссылками; без него — обычный диалог с моделью. */
    val projectId: String? = null,
    val serviceId: String? = null,
    /** Только сам сервис и общие документы проекта, без связанных сервисов (FR-5.4). */
    val serviceOnly: Boolean = false,
    /** Диалог в истории, к которому относится запрос. Без него создаётся новый. */
    val chatId: String? = null,
    /** Контекст из редактора (FR-6.4): файл, выделение, символ под курсором. */
    val ide: IdeContext? = null,
    /**
     * Вопрос или просьба изменить код (FR-11.1). По умолчанию — вопрос: так работают клиенты,
     * которые не знают об агенте, и MCP. [ChatMode.AUTO] — решает ядро и сообщает решение событием [ChatEvent.Mode].
     */
    val mode: ChatMode = ChatMode.QUESTION,
    /** Предыдущий набор изменений агента в этом диалоге: следующая просьба продолжает его (FR-11.3). */
    val changeSet: ChangeSet? = null,
)

@Serializable
enum class ChatMode { AUTO, QUESTION, CHANGE }

/** Что открыто в редакторе в момент вопроса. */
@Serializable
data class IdeContext(
    val filePath: String,
    /** Путь для показа: от корня проекта IDE. */
    val displayPath: String = filePath,
    val language: String? = null,
    /** Выделенный текст; без выделения — `null`. */
    val selection: String? = null,
    val selectionStartLine: Int? = null,
    val selectionEndLine: Int? = null,
    /** Класс и метод под курсором: `OrderService.pay`. */
    val symbol: String? = null,
    val caretLine: Int? = null,
    /** Выделения не было: [selection] — весь файл или класс под курсором, взятые автоматически. */
    val autoSelected: Boolean = false,
)

@Serializable
data class TokenUsage(val inputTokens: Int? = null, val outputTokens: Int? = null)

/** События потокового ответа. В SSE каждое событие — строка `data:` с JSON. */
@Serializable
sealed interface ChatEvent {
    /** Первое событие: идентификатор диалога в истории. */
    @Serializable
    @SerialName("started")
    data class Started(val chatId: String) : ChatEvent

    /** Найденные фрагменты переданы модели; ответ ещё не начался. */
    @Serializable
    @SerialName("retrieved")
    data class Retrieved(val fragments: Int, val scopes: List<String>) : ChatEvent

    /** Ссылки на источники, которые модель указала в ответе. [invalid] — номера, которых не было среди фрагментов. */
    @Serializable
    @SerialName("citations")
    data class Citations(val citations: List<Citation>, val invalid: List<Int> = emptyList()) : ChatEvent

    @Serializable
    @SerialName("delta")
    data class Delta(val text: String) : ChatEvent

    @Serializable
    @SerialName("done")
    data class Done(val usage: TokenUsage? = null, val model: String? = null) : ChatEvent

    @Serializable
    @SerialName("error")
    data class Error(val message: String) : ChatEvent

    /** Как ядро поняло сообщение в режиме [ChatMode.AUTO]: [mode] — QUESTION или CHANGE. */
    @Serializable
    @SerialName("mode")
    data class Mode(val mode: ChatMode, val byModel: Boolean) : ChatEvent

    /** Агент вызывает инструмент (FR-11.5). [summary] — коротко, что именно: «read_file src/A.java». */
    @Serializable
    @SerialName("tool_call")
    data class ToolCall(val id: String, val tool: String, val summary: String) : ChatEvent

    /** Результат вызова: [summary] — первая строка результата или ошибки. */
    @Serializable
    @SerialName("tool_result")
    data class ToolResult(val id: String, val ok: Boolean, val summary: String) : ChatEvent

    /** Набор изменений агента: на диск не записан, применяет пользователь (FR-11.3). */
    @Serializable
    @SerialName("changes")
    data class Changes(val changeSet: ChangeSet) : ChatEvent
}

@Serializable
data class ErrorResponse(val error: String)
