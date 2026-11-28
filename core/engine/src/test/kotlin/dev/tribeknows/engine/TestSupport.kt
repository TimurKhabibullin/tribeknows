package dev.tribeknows.engine

import dev.tribeknows.llm.LlmEvent
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.llm.LlmRequest
import dev.tribeknows.llm.embed.EmbeddingProvider
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderTestResponse
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.SourceStatus
import dev.tribeknows.protocol.TokenUsage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.sqrt

/**
 * Детерминированные эмбеддинги для тестов: мешок слов, разложенный по хешам.
 * Тексты с общими словами близки, без общих — почти ортогональны.
 */
class FakeEmbeddings(override val modelId: String = "local:fake", override val dimension: Int = 256) : EmbeddingProvider {
    override val maxTokens: Int = 200
    var calls = 0

    override fun countTokens(text: String): Int = words(text).size + 2

    override fun embedDocuments(texts: List<String>): List<FloatArray> {
        calls++
        return texts.map(::vector)
    }

    override fun embedQuery(text: String): FloatArray = vector(text)

    private fun words(text: String) = text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 2 }

    private fun vector(text: String): FloatArray {
        val v = FloatArray(dimension)
        for (w in words(text)) v[Math.floorMod(w.take(6).hashCode(), dimension)] += 1f
        if (v.all { it == 0f }) v[0] = 1f
        val norm = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
        return FloatArray(dimension) { v[it] / norm }
    }
}

/** Модель-заглушка: отвечает заданным текстом и запоминает запрос. */
class ScriptedGateway(var answer: String = "Ответ") : LlmGateway {
    val requests = mutableListOf<LlmRequest>()
    override fun chatStream(request: LlmRequest): Flow<LlmEvent> = flow {
        requests += request
        answer.chunked(7).forEach { emit(LlmEvent.Delta(it)) }
        emit(LlmEvent.Done(TokenUsage(100, 20), request.model.model))
    }
    override suspend fun test(model: ModelSettings, apiKey: String?) = ProviderTestResponse(true, "ok")
}

/** Ядро с моделью-заглушкой анализа. */
fun AnalysisFixture(gateway: LlmGateway) = EngineFixture(llm = gateway)

class EngineFixture(
    val home: Path = Files.createTempDirectory("tribe-engine"),
    val gateway: ScriptedGateway = ScriptedGateway(),
    llm: LlmGateway = gateway,
    val embeddings: MutableMap<String, FakeEmbeddings> = mutableMapOf(),
    autoIndexCode: Boolean = true,
) : AutoCloseable {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val engine = Engine(
        TribePaths(home), llm, SecretStore { null }, scope,
        embeddingFactory = { settings, _ -> embeddings.getOrPut(settings.id) { FakeEmbeddings(settings.id) } },
        autoIndexCode = autoIndexCode,
    )

    /** Ждёт, пока все источники области выйдут из очереди. */
    fun awaitIdle(scope: Scope? = null, timeoutMs: Long = 20_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val pending = engine.sources.sources(scope).any { it.status == SourceStatus.QUEUED || it.status == SourceStatus.INDEXING }
            if (!pending && !engine.ingestion.isBusy) return
            Thread.sleep(30)
        }
        error("Загрузка не завершилась за $timeoutMs мс: " + engine.sources.sources(scope).map { "${it.fileName}=${it.status}" })
    }

    override fun close() {
        scope.cancel()
        engine.close()
    }

    companion object {
        val FORMATS: Path = Path.of(System.getProperty("tribe.testdata"), "formats")
    }
}
