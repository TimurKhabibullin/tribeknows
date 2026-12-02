package dev.tribeknows.eval

import dev.tribeknows.engine.Engine
import dev.tribeknows.engine.SecretStore
import dev.tribeknows.engine.TribePaths
import dev.tribeknows.llm.LangChain4jGateway
import dev.tribeknows.llm.embed.Embeddings
import dev.tribeknows.llm.embed.ModelDownloader
import dev.tribeknows.protocol.ChangeSet
import dev.tribeknows.protocol.FileProblem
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
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readLines

/** Результат сборки и запуска одного теста. */
data class Run(val compiled: Boolean, val tests: Int, val failed: Int, val errors: List<FileProblem>, val failures: List<FileProblem> = emptyList()) {
    val passed get() = compiled && tests > 0 && failed == 0
}

data class ClassResult(val target: String, val testPath: String?, val first: Run?, val fixed: Run?, val seconds: Double, val error: String?)

/**
 * Задача 3.10: доля компилирующихся и проходящих сгенерированных тестов. Для каждого класса — генерация теста,
 * сборка и запуск только его через Maven (без сети), при ошибке компиляции — один круг «Исправить» с ошибками компилятора.
 *
 * `./gradlew :eval:genEval --args="<копия Maven-проекта> <файл классов> <provider:model> [JAVA_HOME]"`.
 * Проект меняется на время прогона и возвращается в исходное состояние после каждого класса.
 */
@OptIn(ExperimentalPathApi::class)
fun main(args: Array<String>) {
    val root = Path.of(args[0]).toRealPath()
    val classes = Path.of(args[1]).readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    val modelArg = args.getOrElse(2) { "ollama:gemma3:4b" }
    val (provider, model) = modelArg.split(":", limit = 2)
    val javaHome = args.getOrElse(3) { System.getProperty("java.home") }
    val home = Files.createTempDirectory("tribe-geneval")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val engine = Engine(TribePaths(home), LangChain4jGateway(), SecretStore(), scope, embeddingFactory = { s, key ->
        Embeddings.create(s, key, ModelDownloader(Path.of(System.getProperty("user.home"), ".tribe", "models")) { _, _, _, _ -> })
    })
    val results = ArrayList<ClassResult>()
    val artifacts = Path.of("eval/build/gen-eval", modelArg.replace(':', '_').replace('/', '_')).toAbsolutePath()
    artifacts.deleteRecursively()
    try {
        engine.settings.put(Settings(codegen = ModelSettings(ProviderKind.valueOf(provider.uppercase()), model)))
        val p = engine.registry.createProject("Eval")
        val service = engine.registry.createService(p.id, root.fileName.toString(), root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
        while (engine.ingestion.isBusy) Thread.sleep(200)
        for (target in classes) {
            println("== $target")
            val started = System.nanoTime()
            var written: Path? = null
            var original: String? = null
            try {
                val set = generate(engine, GenerateRequest(GenerationKind.TESTS, serviceId = service.id, targetPath = root.resolve(target).toString()))
                val file = set.files.single()
                written = Path.of(file.absolutePath)
                original = if (Files.exists(written)) Files.readString(written) else null
                Files.createDirectories(written.parent)
                Files.writeString(written, file.content)
                val first = maven(root, file.path, javaHome)
                save(artifacts, results.size, file.path, "first", file.content, first)
                println("   сгенерирован: компиляция ${ok(first.compiled)}, тестов ${first.tests}, упало ${first.failed}")
                var fixed: Run? = null
                if (!first.passed) {
                    // Как кнопка «Исправить»: модель получает файл и ошибки компилятора или упавшие тесты
                    val problems = first.errors.ifEmpty { first.failures }.ifEmpty { listOf(FileProblem(file.path, null, "тесты падают: ${first.failed} из ${first.tests}")) }
                    val again = generate(engine, GenerateRequest(GenerationKind.FIX, serviceId = service.id, previous = set.copy(files = listOf(file.copy(content = Files.readString(written)))), problems = problems))
                    Files.writeString(written, again.files.single().content)
                    fixed = maven(root, file.path, javaHome)
                    save(artifacts, results.size, file.path, "fixed", again.files.single().content, fixed)
                    println("   после исправления: компиляция ${ok(fixed.compiled)}, тестов ${fixed.tests}, упало ${fixed.failed}")
                }
                results += ClassResult(target, file.path, first, fixed, (System.nanoTime() - started) / 1e9, null)
            } catch (e: Exception) {
                println("   ошибка: ${e.message}")
                results += ClassResult(target, null, null, null, (System.nanoTime() - started) / 1e9, e.message)
            } finally {
                written?.let { if (original != null) Files.writeString(it, original) else Files.deleteIfExists(it) }
            }
        }
        report(results, modelArg)
    } finally {
        scope.cancel()
        engine.close()
        home.deleteRecursively()
    }
}

private fun ok(b: Boolean) = if (b) "да" else "нет"

/** Сгенерированный тест и что о нём сказали компилятор и JUnit — чтобы разбирать причины, а не только считать. */
private fun save(dir: Path, index: Int, testPath: String, stage: String, code: String, run: Run) {
    Files.createDirectories(dir)
    val name = "%02d-%s-%s".format(index + 1, testPath.substringAfterLast('/').substringBefore('.'), stage)
    Files.writeString(dir.resolve("$name.java"), code)
    val problems = (run.errors + run.failures).joinToString("\n") { "${it.line ?: "-"}: ${it.message}" }
    Files.writeString(dir.resolve("$name.txt"), "компиляция ${ok(run.compiled)}, тестов ${run.tests}, упало ${run.failed}\n$problems\n")
}

private fun generate(engine: Engine, request: GenerateRequest): ChangeSet {
    val events = runBlocking { engine.codegen.generate(request).toList() }
    events.filterIsInstance<GenerateEvent.Error>().firstOrNull()?.let { throw IllegalStateException(it.message) }
    return events.filterIsInstance<GenerateEvent.Done>().single().changeSet
}

/** Ошибка компилятора вместе со строками `symbol:` и `location:` под ней — без них «cannot find symbol» бесполезен. */
private val COMPILE_ERROR = Regex("""\[ERROR] (/[^:\[]+\.java):\[(\d+),\d+] (.+)((?:\n\s+(?:symbol|location|required|found|reason):.+)*)""")
/** Упавший тест из сводки Surefire: `[ERROR]   OwnerTest.addsPet:42 expected: <1> but was: <2>`. */
private val TEST_FAILURE = Regex("""(?m)^\[ERROR]\s{2,}(\w+)\.(\w+):(\d+)\s+(.+)$""")
private val TESTS_RUN = Regex("""Tests run: (\d+), Failures: (\d+), Errors: (\d+)""")

/** Сборка модуля и запуск только сгенерированного теста; без сети (`-o`). */
private fun maven(root: Path, testPath: String, javaHome: String): Run {
    val module = testPath.substringBefore('/')
    val testClass = testPath.substringAfterLast('/').substringBefore('.')
    val process = ProcessBuilder(
        root.resolve("mvnw").toString(), "-B", "-o", "-pl", module, "test",
        "-Dtest=$testClass", "-Dsurefire.failIfNoSpecifiedTests=false", "-DfailIfNoTests=false",
    ).directory(root.toFile()).redirectErrorStream(true).apply { environment()["JAVA_HOME"] = javaHome }.start()
    val output = process.inputStream.bufferedReader().readText()
    process.waitFor(10, TimeUnit.MINUTES)
    val errors = COMPILE_ERROR.findAll(output).map { m ->
        val rel = runCatching { root.relativize(Path.of(m.groupValues[1])).toString() }.getOrDefault(m.groupValues[1])
        val details = m.groupValues[4].lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("; ")
        FileProblem(rel, m.groupValues[2].toInt(), m.groupValues[3].trim() + if (details.isNotEmpty()) " ($details)" else "")
    }.filter { it.path == testPath }.distinct().take(30).toList()
    val compiled = !output.contains("COMPILATION ERROR")
    val totals = TESTS_RUN.findAll(output).lastOrNull()
    val tests = totals?.groupValues?.get(1)?.toInt() ?: 0
    val failed = (totals?.groupValues?.get(2)?.toInt() ?: 0) + (totals?.groupValues?.get(3)?.toInt() ?: 0)
    val failures = TEST_FAILURE.findAll(output).filter { it.groupValues[1] == testClass }.map { m ->
        FileProblem(testPath, m.groupValues[3].toInt(), "тест ${m.groupValues[2]} падает: ${m.groupValues[4].trim()}")
    }.distinct().take(30).toList()
    return Run(compiled, tests, failed, errors, failures)
}

private fun report(results: List<ClassResult>, model: String) {
    val n = results.size
    fun share(f: (ClassResult) -> Boolean) = "%d из %d".format(results.count(f), n)
    val text = buildString {
        appendLine("# Сгенерированные тесты: компиляция и прохождение")
        appendLine("Дата: ${LocalDate.now()}. Модель: $model. Классов: $n.")
        appendLine()
        appendLine("| Класс | Компилируется | Проходит | После «Исправить»: компилируется | проходит | Тестов | Время, с |")
        appendLine("|---|---|---|---|---|---|---|")
        for (r in results) {
            val final = r.fixed ?: r.first
            appendLine("| ${r.target.substringAfterLast('/')} | ${r.first?.compiled?.let(::ok) ?: "—"} | ${r.first?.passed?.let(::ok) ?: "—"} | " +
                "${final?.compiled?.let(::ok) ?: "—"} | ${final?.passed?.let(::ok) ?: "—"} | ${final?.tests ?: 0} | %.0f |".format(r.seconds))
        }
        appendLine()
        appendLine("Сразу: компилируется ${share { it.first?.compiled == true }}, проходит ${share { it.first?.passed == true }}.")
        appendLine("После одного круга «Исправить»: компилируется ${share { (it.fixed ?: it.first)?.compiled == true }}, проходит ${share { (it.fixed ?: it.first)?.passed == true }}.")
    }
    println(text)
    val out = Path.of("eval/build/gen-eval").toAbsolutePath()
    Files.createDirectories(out)
    println("Сгенерированные тесты и ошибки: ${out.resolve(model.replace(':', '_').replace('/', '_'))}")
    Files.writeString(out.resolve("report-${model.replace(':', '_').replace('/', '_')}.md"), text)
    println("Отчёт: $out")
}
