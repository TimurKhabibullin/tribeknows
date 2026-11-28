package dev.tribeknows.llm.embed

/**
 * Модель эмбеддингов. Документы и запросы кодируются раздельно:
 * у части моделей (e5, Gemini) для них разные префиксы или режимы.
 */
interface EmbeddingProvider : AutoCloseable {
    /** Записывается в метаданные индекса; смена значения требует пересборки (FR-4.4). */
    val modelId: String

    val dimension: Int

    /** Предел длины фрагмента в токенах этой модели, с запасом под служебные префиксы. */
    val maxTokens: Int

    /** Сколько текстов отправлять за один вызов. */
    val batchSize: Int get() = 32

    fun countTokens(text: String): Int

    fun embedDocuments(texts: List<String>): List<FloatArray>

    fun embedQuery(text: String): FloatArray

    override fun close() {}
}

class EmbeddingException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
