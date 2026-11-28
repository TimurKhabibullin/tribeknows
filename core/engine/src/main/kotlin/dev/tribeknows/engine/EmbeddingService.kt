package dev.tribeknows.engine

import dev.tribeknows.llm.embed.EmbeddingProvider
import dev.tribeknows.llm.embed.Embeddings
import dev.tribeknows.llm.embed.ModelDownloader
import dev.tribeknows.protocol.CoreEvent
import dev.tribeknows.protocol.EmbeddingProviderKind
import dev.tribeknows.protocol.EmbeddingSettings
import dev.tribeknows.protocol.ProviderKind

/**
 * Текущая модель эмбеддингов. Создаётся при первом обращении (встроенная модель при этом скачивается)
 * и пересоздаётся, когда в настройках выбрана другая.
 */
class EmbeddingService(
    private val settings: SettingsStore,
    private val secrets: SecretStore,
    paths: TribePaths,
    events: EventBus,
    private val factory: (EmbeddingSettings, String?) -> EmbeddingProvider = { s, key ->
        Embeddings.create(s, key, ModelDownloader(paths.modelsDir) { model, done, total, finished ->
            events.emit(CoreEvent.ModelDownload(model, done, total, finished))
        })
    },
) : AutoCloseable {
    private var provider: EmbeddingProvider? = null

    /** Идентификатор модели из настроек — без создания самой модели. */
    val modelId: String get() = settings.get().embeddings.id

    /** Эмбеддинги считает облачный провайдер: текст документов и кода уходит наружу (FR-9.5). */
    val isCloud: Boolean
        get() = settings.get().embeddings.provider.let { it == dev.tribeknows.protocol.EmbeddingProviderKind.OPENAI || it == dev.tribeknows.protocol.EmbeddingProviderKind.GEMINI }

    @Synchronized
    fun current(): EmbeddingProvider {
        val wanted = settings.get().embeddings
        provider?.let { if (it.modelId == wanted.id) return it }
        provider?.close()
        provider = null
        return factory(wanted, secrets.apiKey(keyFor(wanted.provider))).also { provider = it }
    }

    @Synchronized
    override fun close() {
        provider?.close()
        provider = null
    }

    private fun keyFor(kind: EmbeddingProviderKind): ProviderKind = when (kind) {
        EmbeddingProviderKind.OPENAI -> ProviderKind.OPENAI
        EmbeddingProviderKind.GEMINI -> ProviderKind.GEMINI
        EmbeddingProviderKind.OPENAI_COMPATIBLE -> ProviderKind.OPENAI_COMPATIBLE
        EmbeddingProviderKind.OLLAMA, EmbeddingProviderKind.LOCAL -> ProviderKind.OLLAMA
    }
}
