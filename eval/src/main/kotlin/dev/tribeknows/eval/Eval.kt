package dev.tribeknows.eval

import dev.tribeknows.engine.ChatService
import dev.tribeknows.engine.Engine
import dev.tribeknows.engine.SecretStore
import dev.tribeknows.engine.TribePaths
import dev.tribeknows.engine.index.StoredChunk
import dev.tribeknows.engine.search.SearchService
import dev.tribeknows.llm.LangChain4jGateway
import dev.tribeknows.llm.embed.Embeddings
import dev.tribeknows.llm.embed.ModelDownloader
import dev.tribeknows.protocol.EmbeddingProviderKind
import dev.tribeknows.protocol.EmbeddingSettings
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.Settings
import dev.tribeknows.protocol.SourceStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** Эталонный вопрос: ответ должен быть во фрагменте файла [file], содержащем [phrase]. */
data class Question(val text: String, val file: String, val phrase: String)

data class Ranks(val hybrid: Int?, val vector: Int?, val bm25: Int?)

data class ModelReport(
    val model: String,
    val dimension: Int,
    val chunks: Int,
    val indexSeconds: Double,
    val ranks: List<Pair<Question, Ranks>>,
    val inBaseSimilarity: List<Double>,
    val outOfBase: List<Pair<String, Double>>,
    val queryMs: Double,
    val byWeight: Map<Double, List<Int?>> = emptyMap(),
    /** Порог → (ошибочно отклонено из базы, пропущено вне базы). */
    val thresholds: Map<Double, Pair<Int, Int>> = emptyMap(),
)

private fun recall(ranks: List<Int?>, k: Int) = ranks.count { it != null && it <= k }.toDouble() / ranks.size
private fun mrr(ranks: List<Int?>) = ranks.sumOf { if (it == null) 0.0 else 1.0 / it } / ranks.size

@OptIn(ExperimentalPathApi::class)
fun evaluate(modelName: String, data: Path, workDir: Path, modelsDir: Path): ModelReport {
    val home = workDir.resolve(modelName)
    if (Files.exists(home)) home.deleteRecursively()
    val paths = TribePaths(home)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val settings = EmbeddingSettings(EmbeddingProviderKind.LOCAL, modelName)
    val engine = Engine(paths, LangChain4jGateway(), SecretStore { null }, scope, embeddingFactory = { s, key ->
        Embeddings.create(s, key, ModelDownloader(modelsDir) { m, done, total, finished ->
            if (finished || done % 20_000_000 < 4_100_000) println("  загрузка $m: ${done / 1_000_000} из ${total / 1_000_000} МБ")
        })
    })
    try {
        engine.settings.put(Settings(embeddings = settings))
        println("== $modelName")
        val provider = engine.embeddings.current() // скачивание модели не входит в замер индексации
        val project = engine.registry.createProject("Eval")
        val projectScope = Scope.project(project.id)

        val started = System.nanoTime()
        val r = engine.ingestion.add(projectScope, listOf(data.resolve("docs").toString()))
        check(r.rejected.isEmpty()) { r.rejected.toString() }
        while (engine.sources.sources(projectScope).any { it.status == SourceStatus.QUEUED || it.status == SourceStatus.INDEXING }) Thread.sleep(50)
        val indexSeconds = (System.nanoTime() - started) / 1e9
        val failed = engine.sources.sources(projectScope).filter { it.status == SourceStatus.FAILED }
        check(failed.isEmpty()) { "Не загрузились: " + failed.map { "${it.fileName}: ${it.error}" } }
        val index = engine.indexes.index(projectScope)
        val chunks = index.chunkCount
        println("  проиндексировано ${engine.sources.sources(projectScope).size} документов, $chunks фрагментов за %.1f с".format(indexSeconds))

        val questions = Files.readAllLines(data.resolve("questions.tsv")).filter { it.isNotBlank() && !it.startsWith("#") }.map {
            val (q, f, p) = it.split('\t')
            Question(q, f, p)
        }
        val scopes = engine.search.scopesFor(project.id, null)
        fun matches(q: Question, title: String, text: String) = title == q.file && q.phrase in text
        fun rankOf(q: Question, hits: List<StoredChunk>) = hits.indexOfFirst { matches(q, it.title, it.text) }.takeIf { it >= 0 }?.plus(1)

        val similarities = ArrayList<Double>()
        var totalMs = 0.0
        val ranks = questions.map { q ->
            val t0 = System.nanoTime()
            val result = engine.search.search(q.text, scopes, limit = 10)
            totalMs += (System.nanoTime() - t0) / 1e6
            result.bestSimilarity?.let { similarities += it }
            val hybrid = result.hits.indexOfFirst { matches(q, it.link.title, it.text) }.takeIf { it >= 0 }?.plus(1)
            val vector = rankOf(q, index.searchVector(provider.embedQuery(q.text), 10))
            val bm25 = rankOf(q, index.searchText(q.text, 10))
            q to Ranks(hybrid, vector, bm25)
        }
        val outOfBase = Files.readAllLines(data.resolve("out-of-base.txt")).filter { it.isNotBlank() && !it.startsWith("#") }.map { q ->
            q to (engine.search.search(q, scopes, limit = 10).bestSimilarity ?: 0.0)
        }
        // Подбор веса BM25 в объединении рангов
        val weights = listOf(0.0, 0.25, 0.5, 0.75, 1.0)
        val byWeight = weights.associateWith { w ->
            val svc = SearchService(engine.registry, engine.indexes, engine.embeddings, textWeight = w)
            questions.map { q -> svc.search(q.text, scopes, 10).hits.indexOfFirst { matches(q, it.link.title, it.text) }.takeIf { it >= 0 }?.plus(1) }
        }
        // Подбор порога отказа: сколько вопросов из базы ошибочно отклонено и сколько вопросов вне базы пропущено к модели
        val inResults = questions.map { engine.search.search(it.text, scopes, 10) }
        val outResults = outOfBase.map { engine.search.search(it.first, scopes, 10) }
        val thresholds = (76..86).map { it / 100.0 }.associateWith { t ->
            inResults.count { ChatService.relevantHits(it, t).isEmpty() } to outResults.count { ChatService.relevantHits(it, t).isNotEmpty() }
        }
        return ModelReport(modelName, provider.dimension, chunks, indexSeconds, ranks, similarities, outOfBase, totalMs / questions.size, byWeight, thresholds)
    } finally {
        scope.cancel()
        engine.close()
    }
}

fun report(reports: List<ModelReport>): String = buildString {
    appendLine("# Оценка поиска TribeKnows")
    appendLine()
    appendLine("Дата: ${LocalDate.now()}. Корпус: testdata/eval (11 документов, русский и английский, 6 форматов), ${reports.first().ranks.size} вопросов, ${reports.first().outOfBase.size} вопросов вне базы.")
    appendLine("Ответ найден, если среди результатов есть фрагмент ожидаемого файла с ключевой фразой.")
    appendLine()
    appendLine("| Модель | Размерность | Фрагментов | Индексация, с | Запрос, мс | Режим | Recall@1 | Recall@3 | Recall@10 | MRR |")
    appendLine("|---|---|---|---|---|---|---|---|---|---|")
    for (r in reports) {
        for ((mode, sel) in listOf<Pair<String, (Ranks) -> Int?>>("гибридный" to { it.hybrid }, "только векторы" to { it.vector }, "только BM25" to { it.bm25 })) {
            val ranks = r.ranks.map { sel(it.second) }
            appendLine("| ${r.model} | ${r.dimension} | ${r.chunks} | %.1f | %.0f | $mode | %.2f | %.2f | %.2f | %.3f |".format(
                r.indexSeconds, r.queryMs, recall(ranks, 1), recall(ranks, 3), recall(ranks, 10), mrr(ranks)))
        }
    }
    for (r in reports) {
        appendLine()
        appendLine("## ${r.model}")
        appendLine()
        val inBase = r.inBaseSimilarity.sorted()
        appendLine("Наибольшая косинусная близость по вопросу: в базе — мин. %.3f, медиана %.3f; вне базы — макс. %.3f, медиана %.3f.".format(
            inBase.first(), inBase[inBase.size / 2], r.outOfBase.maxOf { it.second }, r.outOfBase.map { it.second }.sorted()[r.outOfBase.size / 2]))
        val missed = r.ranks.filter { it.second.hybrid == null || it.second.hybrid!! > 3 }
        if (missed.isNotEmpty()) {
            appendLine()
            appendLine("Вопросы, где нужный фрагмент ниже третьего места (гибридный / векторы / BM25):")
            appendLine()
            missed.forEach { (q, rk) -> appendLine("- ${q.text} → ${q.file}: ${rk.hybrid ?: "—"} / ${rk.vector ?: "—"} / ${rk.bm25 ?: "—"}") }
        }
        appendLine()
        appendLine("Вес BM25 в объединении (гибридный режим): " + r.byWeight.entries.joinToString("; ") { (w, rk) ->
            "%.2f → R@1 %.2f, R@3 %.2f, R@10 %.2f, MRR %.3f".format(w, recall(rk, 1), recall(rk, 3), recall(rk, 10), mrr(rk))
        })
        appendLine()
        appendLine("Порог отказа → ошибочно отклонено из ${r.ranks.size} / пропущено к модели из ${r.outOfBase.size}: " +
            r.thresholds.entries.joinToString("; ") { (t, v) -> "%.2f → %d / %d".format(t, v.first, v.second) })
        appendLine()
        appendLine("Вне базы:")
        appendLine()
        r.outOfBase.forEach { (q, s) -> appendLine("- %.3f — %s".format(s, q)) }
    }
}

fun main(args: Array<String>) {
    val data = Path.of(System.getProperty("tribe.eval.data") ?: "testdata/eval")
    val out = Path.of(System.getProperty("tribe.eval.out") ?: "eval/build/eval")
    val modelsDir = Path.of(System.getProperty("user.home"), ".tribe", "models")
    val models = args.toList().ifEmpty { listOf(EmbeddingSettings.DEFAULT_LOCAL_MODEL) }
    Files.createDirectories(out)
    val reports = models.map { evaluate(it, data, out.resolve("work"), modelsDir) }
    val text = report(reports)
    val file = out.resolve("report.md")
    Files.writeString(file, text)
    println()
    println(text)
    println("Отчёт: $file")
    println("Порог отказа в коде: " + models.joinToString { "$it → ${ChatService.defaultThreshold("local:$it")}" })
}
