package dev.tribeknows.engine.generate

import dev.tribeknows.engine.analysis.FactsCollector
import dev.tribeknows.engine.analysis.NoteFiles
import dev.tribeknows.engine.analysis.ScannedFile
import dev.tribeknows.engine.analysis.ServiceScan
import dev.tribeknows.engine.code.CodeChunker
import dev.tribeknows.engine.code.CodeFiles
import dev.tribeknows.engine.code.CodeLang
import dev.tribeknows.engine.code.ParsedCode
import dev.tribeknows.protocol.FileAction
import dev.tribeknows.protocol.PlannedFile
import dev.tribeknows.protocol.ServiceNotes
import dev.tribeknows.protocol.SymbolKind
import dev.tribeknows.protocol.UsedSource
import dev.tribeknows.protocol.UsedSourceKind
import java.nio.file.Files
import java.nio.file.Path

/** Целевой файл генерации: класс для тестов или сущность для CRUD. */
class Target(val relative: String, val lang: CodeLang, val text: String, val parsed: ParsedCode) {
    val mainType get() = parsed.types.firstOrNull { it.outer == null }
    val name: String get() = mainType?.name ?: relative.substringAfterLast('/').substringBefore('.')
    val extension: String get() = relative.substringAfterLast('.')
}

/** Файл-образец с причиной выбора — для запроса и для отчёта (FR-7.7). */
data class Sample(val file: ScannedFile, val reason: String)

/**
 * Контекст генерации (FR-7.2): заметки, образцы, целевой класс и его зависимости.
 * Всё собирается в ядре по индексу и разбору кода — одинаково для плагина и для MCP.
 */
class GenContextBuilder(private val scan: ServiceScan) {
    private val chunker = CodeChunker({ it.length / 3 + 1 }, maxTokens = 512)

    fun target(path: Path, text: String?): Target {
        val relative = runCatching { scan.root.relativize(path).toString().replace('\\', '/') }.getOrNull()
            ?.takeIf { !it.startsWith("..") } ?: throw IllegalArgumentException("Файл $path не относится к сервису ${scan.service.name}")
        val lang = CodeFiles.langOf(path.fileName.toString())
        if (lang != CodeLang.JAVA && lang != CodeLang.KOTLIN) throw IllegalArgumentException("Генерация поддерживает классы Java и Kotlin, а не ${path.fileName}")
        val content = text ?: Files.readString(path)
        return Target(relative, lang, content, chunker.chunk(relative, lang, content))
    }

    /** Заметки сервиса без служебного заголовка; `domain-model` — только разделы о нужных сущностях. */
    fun notes(names: List<String>, focus: List<String> = emptyList()): List<Pair<String, String>> = names.mapNotNull { name ->
        val f = NoteFiles.notePath(scan.root, name)
        if (!Files.isRegularFile(f)) return@mapNotNull null
        var body = NoteFiles.parse(Files.readString(f)).body.trim()
        if (name == ServiceNotes.DOMAIN_MODEL && focus.isNotEmpty()) body = relevantSections(body, focus)
        if (body.isBlank()) null else "${NoteFiles.DIR}/$name.md" to body
    }

    private fun relevantSections(markdown: String, words: List<String>): String {
        val sections = markdown.split(Regex("(?m)^(?=#{1,3} )"))
        val hits = sections.filter { s -> words.any { w -> s.contains(w, ignoreCase = true) } }
        return (sections.take(1) + hits).distinct().joinToString("").ifBlank { markdown }
    }

    /** Типы сервиса, на которые ссылается текст: их сигнатуры нужны модели, чтобы не выдумывать методы. */
    fun dependencies(text: String, exclude: Set<String>, limit: Int = 8): List<ScannedFile> {
        val names = IDENTIFIER.findAll(text).map { it.value }.toSet()
        return scan.mainCode.filter { f -> f.relative !in exclude && f.parsed.types.any { it.name in names } }
            .sortedByDescending { scan.rankOf(it) }.take(limit)
    }

    // ---------- Тесты ----------

    /** Принятый суффикс тестов: `Test`, `Tests`, `IT` или `Spec` — по большинству существующих. */
    fun testSuffix(): String {
        val counts = scan.tests.mapNotNull { f -> TEST_SUFFIXES.firstOrNull { f.relative.substringAfterLast('/').substringBefore('.').endsWith(it) } }
            .groupingBy { it }.eachCount()
        return counts.filterKeys { it != "IT" }.maxByOrNull { it.value }?.key ?: "Test"
    }

    fun existingTests(target: Target): List<ScannedFile> = scan.tests.filter { f ->
        val base = f.relative.substringAfterLast('/').substringBefore('.')
        TEST_SUFFIXES.any { base == target.name + it }
    }

    /** Путь теста рядом с классом: `src/main/java/…/Foo.java` → `src/test/java/…/FooTest.java`. */
    fun testPath(target: Target): String {
        val dir = target.relative.substringBeforeLast('/', "")
        val testDir = when {
            dir.contains("/src/main/") -> dir.replace("/src/main/", "/src/test/")
            dir.startsWith("src/main/") -> "src/test/" + dir.removePrefix("src/main/")
            else -> dir
        }
        return (if (testDir.isEmpty()) "" else "$testDir/") + target.name + testSuffix() + "." + target.extension
    }

    /**
     * Образцы тестов: тесты классов того же вида (сервис — тест сервиса), ближе по пакету — выше.
     * Так модель видит, какие тесты здесь пишут для такого класса: модульный с моками или срез Spring.
     */
    fun testSamples(target: Target, n: Int = 2): List<Sample> {
        val kind = target.parsed.fileKind
        val kindByType = scan.mainCode.flatMap { f -> f.parsed.types.map { it.name to f.kind } }.toMap()
        val own = existingTests(target).map { it.relative }.toSet()
        return scan.tests.filter { it.relative !in own }
            .map { t ->
                val subject = t.relative.substringAfterLast('/').substringBefore('.').removeSuffixes()
                val sameKind = kindByType[subject] == kind
                val score = (if (sameKind) 10 else 0) + commonPrefix(t.relative, target.relative) / 10 - kotlin.math.abs(t.lines - 120) / 100
                Triple(t, score, sameKind)
            }
            .sortedByDescending { it.second }
            .take(n)
            .map { (t, _, same) -> Sample(t, if (same) "тест класса того же вида (${kind.name.lowercase()})" else "тест сервиса") }
    }

    private fun String.removeSuffixes(): String = TEST_SUFFIXES.firstOrNull { endsWith(it) }?.let { removeSuffix(it) } ?: this

    // ---------- CRUD ----------

    /** Слои соседней сущности: репозиторий, сервис, контроллер, маппер, DTO и их тесты. */
    data class Layers(val entity: String, val files: List<ScannedFile>)

    fun neighbourLayers(target: Target): Layers? {
        val entities = scan.mainCode.filter { it.kind == SymbolKind.ENTITY }.flatMap { f -> f.parsed.types.filter { it.outer == null }.map { it.name } }
            .filter { it != target.name }
        return entities.map { e ->
            val files = scan.code.filter { f ->
                val base = f.relative.substringAfterLast('/').substringBefore('.')
                base != e && base.startsWith(e) && LAYER_SUFFIX.matches(base.removePrefix(e).removeSuffixes().ifEmpty { "Test" })
            }
            Layers(e, files)
        }.filter { it.files.isNotEmpty() }
            .maxWithOrNull(compareBy<Layers> { it.files.size }.thenBy { l -> l.files.maxOf { commonPrefix(it.relative, target.relative) } })
    }

    /** План CRUD: те же слои, что у соседней сущности, с её именем, заменённым на имя целевой. */
    fun crudPlan(target: Target, layers: Layers): List<Pair<PlannedFile, ScannedFile>> =
        layers.files.mapNotNull { f ->
            val path = f.relative.substringBeforeLast('/') + "/" + f.relative.substringAfterLast('/').replaceFirst(layers.entity, target.name)
            if (scan.file(path) != null || Files.exists(scan.root.resolve(path))) return@mapNotNull null
            PlannedFile(path, FileAction.CREATE, "${layerName(f)} для ${target.name} по образцу ${f.relative.substringAfterLast('/')}") to f
        }

    private fun layerName(f: ScannedFile): String = when {
        f.isTest -> "тест"
        else -> when (f.kind) {
            SymbolKind.REPOSITORY -> "репозиторий"
            SymbolKind.SERVICE -> "сервис"
            SymbolKind.CONTROLLER -> "контроллер"
            SymbolKind.MAPPER -> "маппер"
            SymbolKind.DTO -> "DTO"
            else -> "класс"
        }
    }

    /** Новая миграция Flyway рядом с последней: `V3__create_visit.sql`. */
    fun migrationPlan(target: Target): Pair<PlannedFile, ScannedFile>? {
        val flyway = scan.files.filter { it.kind == SymbolKind.MIGRATION && FLYWAY.matches(it.relative.substringAfterLast('/')) }
        val last = flyway.maxByOrNull { FLYWAY.find(it.relative.substringAfterLast('/'))!!.groupValues[1].toInt() } ?: return null
        val next = FLYWAY.find(last.relative.substringAfterLast('/'))!!.groupValues[1].toInt() + 1
        val path = last.relative.substringBeforeLast('/') + "/V${next}__create_${snake(target.name)}.sql"
        return PlannedFile(path, FileAction.CREATE, "миграция Flyway: таблица для ${target.name}") to last
    }

    fun used(kind: UsedSourceKind, f: ScannedFile, reason: String) = UsedSource(kind, f.relative, reason)

    companion object {
        private val IDENTIFIER = Regex("\\b[A-Z][A-Za-z0-9_]+\\b")
        val TEST_SUFFIXES = listOf("IntegrationTest", "Tests", "Test", "IT", "Spec")
        private val LAYER_SUFFIX = Regex("Repository|Service|ServiceImpl|Controller|Resource|Mapper|EntityMapper|Dto|DTO|Request|Response|Details|Test|Tests|IT")
        private val FLYWAY = Regex("^V(\\d+)__.*\\.sql$")

        fun snake(name: String) = name.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase()

        private fun commonPrefix(a: String, b: String): Int = a.zip(b).takeWhile { it.first == it.second }.size

        fun outline(f: ScannedFile): String = FactsCollector.outline(f)
    }
}
