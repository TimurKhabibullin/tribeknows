package dev.tribeknows.eval

import dev.tribeknows.engine.Engine
import dev.tribeknows.engine.SecretStore
import dev.tribeknows.engine.TribePaths
import dev.tribeknows.llm.LangChain4jGateway
import dev.tribeknows.llm.embed.Embeddings
import dev.tribeknows.llm.embed.ModelDownloader
import dev.tribeknows.protocol.JobType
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
 * Замер индекса кода на реальном проекте (NFR: 100 тыс. строк за 10 минут на ноутбуке).
 * Запуск: `./gradlew :eval:codeBench --args="<папка сервиса> [запрос…]"`.
 */
@OptIn(ExperimentalPathApi::class)
fun main(args: Array<String>) {
    val root = Path.of(args.firstOrNull() ?: error("Укажите папку сервиса")).toRealPath()
    val queries = args.drop(1)
    val home = Files.createTempDirectory("tribe-codebench")
    val modelsDir = Path.of(System.getProperty("user.home"), ".tribe", "models")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val engine = Engine(TribePaths(home), LangChain4jGateway(), SecretStore { null }, scope, embeddingFactory = { s, key ->
        Embeddings.create(s, key, ModelDownloader(modelsDir) { _, _, _, _ -> })
    })
    try {
        val project = engine.registry.createProject("Bench")
        val started = System.nanoTime()
        val service = engine.registry.createService(project.id, root.fileName.toString(), root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
        while (engine.ingestion.isBusy) Thread.sleep(200)
        val seconds = (System.nanoTime() - started) / 1e9
        val info = engine.code.info(service.id)
        val states = engine.fileStates.all(service.id)
        val lines = states.sumOf { runCatching { root.resolve(it.path).readLines().size }.getOrDefault(0) }
        val job = engine.sources.recentJobs().first { it.type == JobType.CODE_INDEX }
        println("Сервис: $root")
        println("Задача: ${job.state}, файлов ${job.done} из ${job.total}, ошибок ${job.failed}")
        println("Файлов: ${info.files}, строк: $lines, фрагментов: ${info.chunks}")
        println("Время: %.1f с, %.0f строк/с, %.1f фрагментов/с".format(seconds, lines / seconds, info.chunks / seconds))
        println("Ошибки разбора: ${info.parseErrors} файлов (%.1f%%)".format(100.0 * info.parseErrors / maxOf(1, info.files)))
        states.filter { it.parseErrors }.take(15).forEach { println("  ${it.path}") }
        println("По типам: " + info.byKind.entries.sortedByDescending { it.value }.joinToString { "${it.key}=${it.value}" })
        val scopes = engine.search.scopesFor(null, service.id)
        for (q in queries) {
            val t = System.nanoTime()
            val hits = engine.search.search(q, scopes, 5).hits
            println("\n? $q  (%.0f мс)".format((System.nanoTime() - t) / 1e6))
            hits.forEach { println("  %.4f  %s".format(it.score, it.link.label())) }
        }
    } finally {
        scope.cancel()
        engine.close()
        home.deleteRecursively()
    }
}
