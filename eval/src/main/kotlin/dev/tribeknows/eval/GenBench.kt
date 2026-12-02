package dev.tribeknows.eval

import dev.tribeknows.engine.Engine
import dev.tribeknows.engine.SecretStore
import dev.tribeknows.engine.TribePaths
import dev.tribeknows.llm.LangChain4jGateway
import dev.tribeknows.llm.embed.Embeddings
import dev.tribeknows.llm.embed.ModelDownloader
import dev.tribeknows.protocol.GenerateEvent
import dev.tribeknows.protocol.GenerateRequest
import dev.tribeknows.protocol.GenerationKind
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.ServiceKind
import dev.tribeknows.protocol.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * Генерация на настоящей модели: `./gradlew :eval:genBench --args="<папка сервиса> <TESTS|CRUD|FREE> <файл или запрос> <provider:model> [папка для результата]"`.
 * Ничего не пишет в сервис: результат кладётся в отдельную папку.
 */
@OptIn(ExperimentalPathApi::class)
fun main(args: Array<String>) {
    val root = Path.of(args[0]).toRealPath()
    val kind = GenerationKind.valueOf(args[1])
    val arg = args[2]
    val (provider, model) = args.getOrElse(3) { "ollama:gemma3:4b" }.split(":", limit = 2)
    val out = Path.of(args.getOrElse(4) { "eval/build/generation" }).toAbsolutePath()
    val home = Files.createTempDirectory("tribe-gen")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val engine = Engine(TribePaths(home), LangChain4jGateway(), SecretStore(), scope, embeddingFactory = { s, key ->
        Embeddings.create(s, key, ModelDownloader(Path.of(System.getProperty("user.home"), ".tribe", "models")) { _, _, _, _ -> })
    })
    try {
        engine.settings.put(Settings(codegen = ModelSettings(ProviderKind.valueOf(provider.uppercase()), model)))
        val p = engine.registry.createProject("Bench")
        val s = engine.registry.createService(p.id, root.fileName.toString(), root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
        while (engine.ingestion.isBusy) Thread.sleep(200)
        val request = if (kind == GenerationKind.FREE) GenerateRequest(kind, serviceId = s.id, instruction = arg)
        else GenerateRequest(kind, targetPath = root.resolve(arg).toString())
        val started = System.nanoTime()
        val events = runBlocking { engine.codegen.generate(request).toList() }
        val seconds = (System.nanoTime() - started) / 1e9
        events.filterIsInstance<GenerateEvent.Error>().forEach { println("Ошибка: ${it.message}") }
        events.filterIsInstance<GenerateEvent.Context>().forEach { c -> println("Опора: " + c.used.joinToString { "${it.path} (${it.reason})" }) }
        val done = events.filterIsInstance<GenerateEvent.Done>().firstOrNull() ?: return
        println("Готово за %.0f с, токены: ${done.usage}".format(seconds))
        Files.createDirectories(out)
        for (f in done.changeSet.files) {
            val target = out.resolve(f.path)
            Files.createDirectories(target.parent)
            Files.writeString(target, f.content)
            println("${f.action} ${f.path} (${f.content.lines().size} строк)" + if (f.problems.isNotEmpty()) " — проблемы: ${f.problems}" else "")
        }
        println("Результат: $out")
    } finally {
        scope.cancel()
        engine.close()
        home.deleteRecursively()
    }
}
