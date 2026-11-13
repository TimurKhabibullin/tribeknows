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
)

@Serializable
data class Settings(
    val chat: ModelSettings? = null,
    val codegen: ModelSettings? = null,
    val analysis: ModelSettings? = null,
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
)

@Serializable
enum class ChatRole { USER, ASSISTANT }

@Serializable
data class ChatMessage(val role: ChatRole, val text: String)

@Serializable
data class ChatRequest(
    val messages: List<ChatMessage>,
    val role: ModelRole = ModelRole.CHAT,
)

@Serializable
data class TokenUsage(val inputTokens: Int? = null, val outputTokens: Int? = null)

/** События потокового ответа. В SSE каждое событие — строка `data:` с JSON. */
@Serializable
sealed interface ChatEvent {
    @Serializable
    @SerialName("delta")
    data class Delta(val text: String) : ChatEvent

    @Serializable
    @SerialName("done")
    data class Done(val usage: TokenUsage? = null, val model: String? = null) : ChatEvent

    @Serializable
    @SerialName("error")
    data class Error(val message: String) : ChatEvent
}

@Serializable
data class ErrorResponse(val error: String)
