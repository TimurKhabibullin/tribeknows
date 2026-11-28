package dev.tribeknows.eval

import dev.tribeknows.engine.Engine
import dev.tribeknows.engine.SecretStore
import dev.tribeknows.engine.TribePaths
import dev.tribeknows.llm.LangChain4jGateway
import dev.tribeknows.llm.embed.Embeddings
import dev.tribeknows.llm.embed.ModelDownloader
import dev.tribeknows.protocol.ServiceKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readLines

/**
 * Стенд поиска по коду (задача 2.12): эталонные вопросы с ожидаемым файлом, recall@k и MRR.
 * Запуск: `./gradlew :eval:codeEval --args="<папка сервиса> <файл вопросов>"`.
 * Ответ найден, если среди результатов есть фрагмент ожидаемого файла.
 */
@OptIn(ExperimentalPathApi::class)
fun main(args: Array<String>) {
    val root = Path.of(args[0]).toRealPath()
    val questions = Path.of(args[1]).readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('\t') }.map { it[0] to it[1] }
    val home = Files.createTempDirectory("tribe-codeeval")
    val modelsDir = Path.of(System.getProperty("user.home"), ".tribe", "models")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val engine = Engine(TribePaths(home), LangChain4jGateway(), SecretStore { null }, scope, embeddingFactory = { s, key ->
        Embeddings.create(s, key, ModelDownloader(modelsDir) { _, _, _, _ -> })
    })
    try {
        args.getOrNull(2)?.let { engine.settings.put(engine.settings.get().copy(embeddings = dev.tribeknows.protocol.EmbeddingSettings(model = it))) }
        val project = engine.registry.createProject("Eval")
        val service = engine.registry.createService(project.id, "code", root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
        while (engine.ingestion.isBusy) Thread.sleep(200)
        val scopes = engine.search.scopesFor(null, service.id)
        val tops = HashMap<String, List<String>>()
        val codeOnly = ArrayList<Int?>()
        val ranks = questions.map { (q, file) ->
            val all = engine.search.search(q, scopes, 30).hits
            val code = all.filter { it.link.symbolKind != dev.tribeknows.protocol.SymbolKind.DOC }
            codeOnly += code.take(10).indexOfFirst { it.link.title == file }.takeIf { it >= 0 }?.plus(1)
            val hits = all.take(10)
            tops[q] = hits.take(3).map { "${it.link.title.substringAfterLast('/')}${it.link.symbol?.let { s -> " ($s)" } ?: ""}" }
            q to hits.indexOfFirst { it.link.title == file }.takeIf { it >= 0 }?.plus(1)
        }
        fun recall(k: Int) = ranks.count { (_, r) -> r != null && r <= k }.toDouble() / ranks.size
        val mrr = ranks.sumOf { (_, r) -> if (r == null) 0.0 else 1.0 / r } / ranks.size
        println("Вопросов: ${ranks.size}, файлов в индексе: ${engine.code.info(service.id).files}")
        println("Вся выдача: Recall@1 %.2f, Recall@3 %.2f, Recall@10 %.2f, MRR %.3f".format(recall(1), recall(3), recall(10), mrr))
        fun codeRecall(k: Int) = codeOnly.count { it != null && it <= k }.toDouble() / codeOnly.size
        println("Только код:  Recall@1 %.2f, Recall@3 %.2f, Recall@10 %.2f, MRR %.3f".format(codeRecall(1), codeRecall(3), codeRecall(10), codeOnly.sumOf { if (it == null) 0.0 else 1.0 / it } / codeOnly.size))
        println("Ниже третьего места:")
        ranks.filter { (_, r) -> r == null || r > 1 }.forEach { (q, r) -> println("  ${r ?: "—"}  $q\n       ${tops[q]}") }
    } finally {
        scope.cancel()
        engine.close()
        home.deleteRecursively()
    }
}
