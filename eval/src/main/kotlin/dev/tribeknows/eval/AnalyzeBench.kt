package dev.tribeknows.eval

import dev.tribeknows.engine.Engine
import dev.tribeknows.engine.SecretStore
import dev.tribeknows.engine.TribePaths
import dev.tribeknows.engine.analysis.NoteFiles
import dev.tribeknows.llm.LangChain4jGateway
import dev.tribeknows.llm.embed.Embeddings
import dev.tribeknows.llm.embed.ModelDownloader
import dev.tribeknows.protocol.JobType
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.ServiceKind
import dev.tribeknows.protocol.ServiceNotes
import dev.tribeknows.protocol.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.copyToRecursively

/**
 * Анализ сервиса на настоящей модели: время, расход токенов и сами заметки.
 * Запуск: `./gradlew :eval:analyzeBench --args="<папка сервиса> <provider:model> [папка для заметок]"`.
 * Сервис копируется во временную папку: заметки в исходнике не появляются.
 */
@OptIn(ExperimentalPathApi::class)
fun main(args: Array<String>) {
    val source = Path.of(args[0]).toRealPath()
    val (provider, model) = args.getOrElse(1) { "ollama:gemma3:4b" }.split(":", limit = 2)
    val out = Path.of(args.getOrElse(2) { "eval/build/analysis" }).toAbsolutePath()
    val work = Files.createTempDirectory("tribe-analyze").toRealPath()
    val root = work.resolve(source.fileName.toString())
    source.copyToRecursively(root, followLinks = false, overwrite = false)
    val modelsDir = Path.of(System.getProperty("user.home"), ".tribe", "models")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val keys = SecretStore()
    val engine = Engine(TribePaths(work.resolve("home")), LangChain4jGateway(), keys, scope, embeddingFactory = { s, key ->
        Embeddings.create(s, key, ModelDownloader(modelsDir) { _, _, _, _ -> })
    })
    try {
        engine.settings.put(Settings(analysis = ModelSettings(ProviderKind.valueOf(provider.uppercase()), model)))
        val project = engine.registry.createProject("Bench")
        val service = engine.registry.createService(project.id, root.fileName.toString(), root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
        while (engine.ingestion.isBusy) Thread.sleep(200)
        val estimate = engine.analyzer.estimate(service.id)
        println("Оценка: $estimate")
        val started = System.nanoTime()
        engine.analyzer.start(service.id)
        var last = ""
        while (engine.ingestion.isBusy) {
            val job = engine.sources.recentJobs().firstOrNull { it.type == JobType.ANALYZE }
            val line = "${job?.done}/${job?.total} ${job?.current}"
            if (line != last) println("  %.0f с: %s".format((System.nanoTime() - started) / 1e9, line)).also { last = line }
            Thread.sleep(500)
        }
        val seconds = (System.nanoTime() - started) / 1e9
        val job = engine.sources.recentJobs().first { it.type == JobType.ANALYZE }
        val usage = engine.history.usage(project.id)
        println("Итог: ${job.state}, %.0f с, ${job.current}".format(seconds))
        usage.forEach { println("Токены: ${it.model} вход ${it.inputTokens}, выход ${it.outputTokens}, запросов ${it.requests}") }
        Files.createDirectories(out)
        for (name in ServiceNotes.ALL) {
            val f = NoteFiles.notePath(root, name)
            if (Files.exists(f)) Files.copy(f, out.resolve("$name.md"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        println("Заметки: $out")
    } finally {
        scope.cancel()
        engine.close()
    }
}
