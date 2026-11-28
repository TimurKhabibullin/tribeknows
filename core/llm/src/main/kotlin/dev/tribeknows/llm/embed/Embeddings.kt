package dev.tribeknows.llm.embed

import dev.langchain4j.data.segment.TextSegment
import dev.langchain4j.model.embedding.EmbeddingModel
import dev.langchain4j.model.embedding.onnx.HuggingFaceTokenCountEstimator
import dev.langchain4j.model.embedding.onnx.OnnxEmbeddingModel
import dev.langchain4j.model.embedding.onnx.PoolingMode
import dev.langchain4j.model.googleai.GoogleAiEmbeddingModel
import dev.langchain4j.model.ollama.OllamaEmbeddingModel
import dev.langchain4j.model.openai.OpenAiEmbeddingModel
import dev.tribeknows.protocol.EmbeddingProviderKind
import dev.tribeknows.protocol.EmbeddingSettings
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Executors

/** Создаёт провайдера эмбеддингов по настройкам. */
object Embeddings {
    fun create(settings: EmbeddingSettings, apiKey: String?, downloader: ModelDownloader): EmbeddingProvider {
        val key = apiKey?.takeIf { it.isNotBlank() }
        fun requireKey(): String = key ?: throw EmbeddingException("Не задан ключ API для эмбеддингов ${settings.provider.name}")
        val baseUrl = settings.baseUrl?.trim()?.takeIf { it.isNotEmpty() }
        val timeout = Duration.ofMinutes(2)
        return when (settings.provider) {
            EmbeddingProviderKind.LOCAL -> {
                val spec = LocalModels.find(settings.model)
                    ?: throw EmbeddingException("Неизвестная встроенная модель «${settings.model}». Доступны: ${LocalModels.ALL.joinToString { it.name }}")
                LocalOnnxEmbeddings(spec, downloader.ensure(spec), settings.id)
            }
            EmbeddingProviderKind.OLLAMA -> RemoteEmbeddings(
                settings.id,
                OllamaEmbeddingModel.builder().baseUrl(baseUrl ?: "http://localhost:11434").modelName(settings.model).timeout(timeout).build(),
                maxTokens = 500,
            )
            EmbeddingProviderKind.OPENAI -> RemoteEmbeddings(
                settings.id,
                OpenAiEmbeddingModel.builder().apiKey(requireKey()).modelName(settings.model).timeout(timeout)
                    .apply { baseUrl?.let { baseUrl(it) } }.build(),
                maxTokens = 500,
                batchSize = 64,
            )
            EmbeddingProviderKind.OPENAI_COMPATIBLE -> RemoteEmbeddings(
                settings.id,
                OpenAiEmbeddingModel.builder()
                    .baseUrl(baseUrl ?: throw EmbeddingException("Для OpenAI-совместимого сервера нужен адрес API"))
                    .apiKey(key ?: "not-needed").modelName(settings.model).timeout(timeout).build(),
                maxTokens = 500,
            )
            EmbeddingProviderKind.GEMINI -> {
                fun model(task: GoogleAiEmbeddingModel.TaskType) = GoogleAiEmbeddingModel.builder()
                    .apiKey(requireKey()).modelName(settings.model).taskType(task).timeout(timeout)
                    .apply { baseUrl?.let { baseUrl(it) } }.build()
                RemoteEmbeddings(
                    settings.id,
                    model(GoogleAiEmbeddingModel.TaskType.RETRIEVAL_DOCUMENT),
                    queryModel = model(GoogleAiEmbeddingModel.TaskType.RETRIEVAL_QUERY),
                    maxTokens = 500,
                )
            }
        }
    }
}

/** Встроенная модель ONNX: работает в процессе ядра, на процессоре. */
class LocalOnnxEmbeddings(
    private val spec: LocalModelSpec,
    modelDir: Path,
    override val modelId: String,
) : EmbeddingProvider {
    private val executor = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors().coerceIn(1, 8)) { r ->
        Thread(r, "tribe-embed").apply { isDaemon = true }
    }
    private val model = OnnxEmbeddingModel(
        modelDir.resolve(spec.modelFile.name),
        modelDir.resolve(spec.tokenizerFile.name),
        PoolingMode.MEAN,
        executor,
    )
    private val tokenizer = HuggingFaceTokenCountEstimator(modelDir.resolve(spec.tokenizerFile.name))

    override val dimension: Int get() = spec.dimension

    /**
     * LangChain4j молча режет текст длиннее 510 токенов и усредняет части,
     * поэтому длину фрагментов ограничиваем сами, с запасом под префикс.
     */
    override val maxTokens: Int get() = spec.maxSequence - 2 - 16

    override fun countTokens(text: String): Int = tokenizer.estimateTokenCountInText(text)

    override fun embedDocuments(texts: List<String>): List<FloatArray> =
        model.embedAll(texts.map { TextSegment.from(spec.documentPrefix + it) }).content().map { it.vector() }

    override fun embedQuery(text: String): FloatArray = model.embed(spec.queryPrefix + text).content().vector()

    override fun close() {
        executor.shutdownNow()
    }
}

/** Эмбеддинги через внешний сервис: Ollama или облачный провайдер. Размерность узнаётся пробным запросом. */
class RemoteEmbeddings(
    override val modelId: String,
    private val model: EmbeddingModel,
    private val queryModel: EmbeddingModel = model,
    override val maxTokens: Int,
    override val batchSize: Int = 32,
) : EmbeddingProvider {
    override val dimension: Int by lazy { embedQuery("dimension probe").size }

    /** Точный токенизатор провайдера недоступен: оценка с запасом, около трёх символов на токен. */
    override fun countTokens(text: String): Int = (text.length + 2) / 3

    override fun embedDocuments(texts: List<String>): List<FloatArray> = try {
        model.embedAll(texts.map { TextSegment.from(it) }).content().map { it.vector() }
    } catch (e: Exception) {
        throw EmbeddingException("Ошибка эмбеддингов ($modelId): ${e.message}", e)
    }

    override fun embedQuery(text: String): FloatArray = try {
        queryModel.embed(text).content().vector()
    } catch (e: Exception) {
        throw EmbeddingException("Ошибка эмбеддингов ($modelId): ${e.message}", e)
    }
}
