package dev.tribeknows.engine.analysis

import dev.tribeknows.engine.code.CodeChunker
import dev.tribeknows.engine.code.CodeFile
import dev.tribeknows.engine.code.CodeFiles
import dev.tribeknows.engine.code.CodeLang
import dev.tribeknows.engine.code.ParsedCode
import dev.tribeknows.engine.code.TypeInfo
import dev.tribeknows.protocol.Endpoint
import dev.tribeknows.protocol.PackageFacts
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.ServiceFacts
import dev.tribeknows.protocol.SymbolKind
import java.nio.file.Files
import java.nio.file.Path

/** Файл сервиса с разбором. */
class ScannedFile(val file: CodeFile, val text: String, val parsed: ParsedCode) {
    val relative: String get() = file.relative
    val kind: SymbolKind get() = parsed.fileKind
    val isCode: Boolean get() = file.lang == CodeLang.JAVA || file.lang == CodeLang.KOTLIN
    val isTest: Boolean get() = CodeChunker.isTestPath(relative) || kind == SymbolKind.TEST
    val lines: Int get() = text.count { it == '\n' } + 1
}

/** Результат просмотра сервиса: файлы, факты и ранг файлов по числу ссылок на их типы. */
class ServiceScan(
    val service: Service,
    val root: Path,
    val files: List<ScannedFile>,
    val facts: ServiceFacts,
    /** Сколько других файлов ссылается на типы файла — для карты репозитория и выбора образцов. */
    val rank: Map<String, Int>,
) {
    val code: List<ScannedFile> get() = files.filter { it.isCode && !it.file.isNote }
    val mainCode: List<ScannedFile> get() = code.filter { !it.isTest }
    val tests: List<ScannedFile> get() = code.filter { it.isTest }

    fun rankOf(f: ScannedFile) = rank[f.relative] ?: 0

    /** Лучшие образцы вида: чаще всего используемые, средней длины. */
    fun samples(kind: SymbolKind, n: Int, from: List<ScannedFile> = mainCode): List<ScannedFile> =
        from.filter { it.kind == kind }.sortedWith(compareByDescending<ScannedFile> { rankOf(it) }.thenBy { kotlin.math.abs(it.lines - 80) }).take(n)

    fun file(relative: String): ScannedFile? = files.firstOrNull { it.relative == relative }
}

/**
 * Детерминированные факты о сервисе (FR-3.1, задача 2.4): сборка, технологии, пакеты, типы, точки входа, тесты.
 * Модель получает их готовыми и обобщает, а не выискивает сама.
 */
object FactsCollector {
    private val cheap = CodeChunker({ it.length / 3 + 1 }, maxTokens = 512)

    fun scan(service: Service, exclude: Set<Path> = emptySet()): ServiceScan {
        val root = Path.of(service.rootPath)
        val files = CodeFiles.list(root, exclude).mapNotNull { f ->
            val bytes = runCatching { Files.readAllBytes(f.path) }.getOrNull() ?: return@mapNotNull null
            if (CodeFiles.looksBinary(bytes)) return@mapNotNull null
            val text = String(bytes, Charsets.UTF_8)
            ScannedFile(f, text, runCatching { cheap.chunk(f, text) }.getOrNull() ?: return@mapNotNull null)
        }
        val rank = rank(files)
        return ServiceScan(service, root, files, facts(service, root, files), rank)
    }

    private fun facts(service: Service, root: Path, files: List<ScannedFile>): ServiceFacts {
        val code = files.filter { it.isCode && !it.file.isNote }
        val main = code.filter { !it.isTest }
        val tests = code.filter { it.isTest }
        val build = BuildFiles.read(root, files.filter { it.relative.substringAfterLast('/') in BUILD_NAMES }.map { it.relative })

        val packages = main.groupBy { it.parsed.packageName ?: "(без пакета)" }.map { (name, list) ->
            PackageFacts(name, list.size, list.groupingBy { it.kind }.eachCount())
        }.sortedBy { it.name }

        val topTypes = main.flatMap { f -> f.parsed.types.filter { it.outer == null }.map { f to it } }
        val typesByKind = topTypes.groupBy({ it.second.kind }, { it.second.qualifiedName }).mapValues { it.value.sorted().take(30) }

        val endpoints = main.filter { it.kind == SymbolKind.CONTROLLER }.flatMap { endpoints(it) }
        val listeners = main.flatMap { annotated(it, LISTENER) { args -> topics(args) } }
        val scheduled = main.flatMap { annotated(it, SCHEDULED) { args -> args.trim().ifEmpty { "" } } }

        val testAnnotations = HashMap<String, Int>()
        for (t in tests) {
            val found = HashSet<String>()
            TEST_MARKERS.forEach { (label, regex) -> if (regex.containsMatchIn(t.text)) found += label }
            TEST_BASE.findAll(t.text).forEach { m -> m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }?.let { found += "extends $it" } }
            found.forEach { testAnnotations.merge(it, 1, Int::plus) }
        }

        return ServiceFacts(
            serviceId = service.id,
            name = service.name,
            buildTool = build.tool,
            languages = code.groupingBy { it.file.lang.name.lowercase().replaceFirstChar { c -> c.uppercase() } }.eachCount(),
            javaVersion = build.javaVersion,
            kotlinVersion = build.kotlinVersion,
            springBootVersion = build.springBootVersion,
            dependencies = build.dependencies,
            technologies = technologies(build, code),
            packages = packages,
            typesByKind = typesByKind,
            endpoints = endpoints,
            listeners = listeners,
            scheduled = scheduled,
            mainClass = topTypes.firstOrNull { it.second.kind == SymbolKind.APPLICATION }?.second?.qualifiedName,
            configFiles = files.filter { it.kind == SymbolKind.CONFIG && !it.isTest }.map { it.relative },
            migrations = files.filter { it.kind == SymbolKind.MIGRATION }.map { it.relative },
            testFiles = tests.size,
            testAnnotations = testAnnotations.toList().sortedByDescending { it.second }.toMap(),
        )
    }

    // ---------- Технологии ----------

    private val TECH_BY_ARTIFACT = listOf(
        "spring-boot-starter-webflux" to "Spring WebFlux",
        "spring-boot-starter-web" to "Spring MVC",
        "spring-boot-starter-data-jpa" to "Spring Data JPA",
        "spring-boot-starter-data-jdbc" to "Spring Data JDBC",
        "spring-boot-starter-data-mongodb" to "Spring Data MongoDB",
        "spring-boot-starter-data-redis" to "Redis",
        "spring-boot-starter-security" to "Spring Security",
        "spring-boot-starter-oauth2" to "OAuth2",
        "spring-boot-starter-validation" to "Bean Validation",
        "spring-boot-starter-actuator" to "Spring Boot Actuator",
        "spring-kafka" to "Kafka (Spring Kafka)",
        "spring-boot-starter-amqp" to "RabbitMQ",
        "spring-cloud-starter-openfeign" to "OpenFeign",
        "flyway" to "Flyway",
        "liquibase" to "Liquibase",
        "lombok" to "Lombok",
        "mapstruct" to "MapStruct",
        "postgresql" to "PostgreSQL",
        "mysql" to "MySQL",
        "h2" to "H2",
        "jackson-module-kotlin" to "Jackson (Kotlin)",
        "kotlinx-coroutines" to "Kotlin Coroutines",
        "resilience4j" to "Resilience4j",
        "springdoc" to "springdoc-openapi",
        "micrometer" to "Micrometer",
        "testcontainers" to "Testcontainers",
        "mockk" to "MockK",
        "mockito" to "Mockito",
        "kotest" to "Kotest",
        "assertj" to "AssertJ",
        "spring-boot-starter-test" to "Spring Boot Test (JUnit 5, Mockito, AssertJ)",
        "junit-jupiter" to "JUnit 5",
        "wiremock" to "WireMock",
        "grpc" to "gRPC",
    )

    private val TECH_BY_IMPORT = listOf(
        "lombok." to "Lombok",
        "org.mapstruct." to "MapStruct",
        "io.mockk." to "MockK",
        "org.mockito." to "Mockito",
        "org.assertj." to "AssertJ",
        "org.testcontainers." to "Testcontainers",
        "reactor.core." to "Project Reactor",
        "kotlinx.coroutines." to "Kotlin Coroutines",
        "org.springframework.kafka." to "Kafka (Spring Kafka)",
        "org.springframework.web.reactive." to "Spring WebFlux",
        "org.springframework.cloud.openfeign." to "OpenFeign",
        "jakarta.persistence." to "JPA (Jakarta Persistence)",
        "javax.persistence." to "JPA (javax.persistence)",
        "jakarta.validation." to "Bean Validation",
        "org.slf4j." to "SLF4J",
        "io.github.oshai.kotlinlogging" to "kotlin-logging",
    )

    private fun technologies(build: BuildInfo, code: List<ScannedFile>): List<String> {
        val out = LinkedHashSet<String>()
        build.springBootVersion?.let { out += "Spring Boot $it" }
        build.kotlinVersion?.let { out += "Kotlin $it" }
        build.javaVersion?.let { out += "Java $it" }
        for (d in build.dependencies) TECH_BY_ARTIFACT.filter { "${d.group}:${d.artifact}".contains(it.first) }.forEach { out += it.second }
        val imports = code.flatMap { it.parsed.imports }
        for ((prefix, name) in TECH_BY_IMPORT) if (imports.any { it.startsWith(prefix) }) out += name
        return out.toList()
    }

    // ---------- Точки входа ----------

    private val MAPPING = Regex("""@(Get|Post|Put|Delete|Patch|Request)Mapping\b(\(([^)]*)\))?""")
    private val LISTENER = Regex("""@(KafkaListener|RabbitListener|JmsListener|SqsListener|StreamListener)\b(\(([^)]*)\))?""")
    private val SCHEDULED = Regex("""@Scheduled\b(\(([^)]*)\))?""")
    private val STRING = Regex("\"([^\"]*)\"")
    private val JAVA_METHOD = Regex("""^\s*(?:(?:public|protected|private|static|final|synchronized|default|abstract)\s+)*[\w<>\[\],.? ]+\s+(\w+)\s*\(""")
    private val KOTLIN_METHOD = Regex("""\bfun\s+(?:<[^>]+>\s+)?(?:[\w.]+\.)?(\w+)\s*\(""")

    private fun endpoints(f: ScannedFile): List<Endpoint> {
        val type = f.parsed.types.firstOrNull { it.kind == SymbolKind.CONTROLLER } ?: return emptyList()
        val base = Regex("""@RequestMapping\s*\(([^)]*)\)""").find(type.signature)?.groupValues?.get(1)?.let { STRING.find(it)?.groupValues?.get(1) } ?: ""
        val lines = f.text.lines()
        val out = ArrayList<Endpoint>()
        // Аннотации самого класса (`@RequestMapping` с базовым путём) — не эндпоинты
        val bodyFrom = type.lineStart - 1 + type.signature.lines().size
        for ((i, line) in lines.withIndex()) {
            if (i < bodyFrom || line.trimStart().startsWith("//")) continue
            val m = MAPPING.find(line) ?: continue
            val args = m.groupValues[3]
            val method = when (m.groupValues[1]) {
                "Request" -> Regex("""RequestMethod\.(\w+)""").find(args)?.groupValues?.get(1) ?: "ANY"
                else -> m.groupValues[1].uppercase()
            }
            val path = STRING.find(args)?.groupValues?.get(1) ?: ""
            val name = methodAfter(lines, i, f.file.lang) ?: continue
            out += Endpoint(method, joinPath(base, path), "${type.name}.$name", f.relative, i + 1)
        }
        return out
    }

    private fun joinPath(a: String, b: String): String {
        val joined = (a.trimEnd('/') + "/" + b.trimStart('/')).trimEnd('/')
        return if (joined.isEmpty()) "/" else if (joined.startsWith("/")) joined else "/$joined"
    }

    private fun annotated(f: ScannedFile, regex: Regex, describe: (String) -> String): List<String> {
        val lines = f.text.lines()
        val type = f.parsed.types.firstOrNull()?.name ?: f.relative.substringAfterLast('/').substringBefore('.')
        return lines.withIndex().mapNotNull { (i, line) ->
            val m = regex.find(line) ?: return@mapNotNull null
            if (line.trimStart().startsWith("//") || line.trimStart().startsWith("import")) return@mapNotNull null
            val args = m.groupValues.getOrNull(m.groupValues.size - 1).orEmpty()
            val name = methodAfter(lines, i, f.file.lang) ?: return@mapNotNull null
            val what = describe(args)
            (if (what.isNotEmpty()) "$what → " else "") + "$type.$name (${f.relative}:${i + 1})"
        }
    }

    private fun topics(args: String): String {
        val keys = Regex("""(topics|queues|destination|value)\s*=\s*(\{[^}]*}|\[[^]]*]|"[^"]*")""").find(args)?.groupValues?.get(2) ?: args
        return STRING.findAll(keys).joinToString(", ") { it.groupValues[1] }.ifEmpty { args.trim() }
    }

    /** Имя метода, к которому относится аннотация на строке [index]. */
    private fun methodAfter(lines: List<String>, index: Int, lang: CodeLang): String? {
        for (j in index..minOf(lines.lastIndex, index + 6)) {
            val l = if (j == index) lines[j].substringAfterLast(")") else lines[j]
            if (l.trimStart().startsWith("@")) continue
            val m = (if (lang == CodeLang.KOTLIN) KOTLIN_METHOD else JAVA_METHOD).find(l) ?: continue
            return m.groupValues[1]
        }
        return null
    }

    // ---------- Тесты ----------

    private val TEST_MARKERS = listOf(
        "@SpringBootTest" to Regex("@SpringBootTest\\b"),
        "@WebMvcTest" to Regex("@WebMvcTest\\b"),
        "@WebFluxTest" to Regex("@WebFluxTest\\b"),
        "@DataJpaTest" to Regex("@DataJpaTest\\b"),
        "@JdbcTest" to Regex("@JdbcTest\\b"),
        "@AutoConfigureMockMvc" to Regex("@AutoConfigureMockMvc\\b"),
        "@ExtendWith(MockitoExtension)" to Regex("MockitoExtension"),
        "@Testcontainers" to Regex("@Testcontainers\\b|@Container\\b"),
        "@MockitoBean / @MockBean" to Regex("@MockitoBean\\b|@MockBean\\b"),
        "@Mock (Mockito)" to Regex("@Mock\\b"),
        "MockK" to Regex("\\bmockk<|@MockK\\b|\\bmockk\\("),
        "@ParameterizedTest" to Regex("@ParameterizedTest\\b"),
        "@Nested" to Regex("@Nested\\b"),
        "AssertJ" to Regex("assertThat\\("),
        "Kotest" to Regex("io\\.kotest"),
    )
    private val TEST_BASE = Regex("""class\s+\w+\s+extends\s+(\w+)|class\s+\w+(?:\([^)]*\))?\s*:\s*(\w+)\(""")

    // ---------- Ранг ----------

    private val IDENTIFIER = Regex("\\b[A-Z][A-Za-z0-9_]+\\b")

    /** Ранг файла — число других файлов, где встречаются имена его типов (как в карте репозитория Aider). */
    private fun rank(files: List<ScannedFile>): Map<String, Int> {
        val owner = HashMap<String, String>()
        for (f in files) if (f.isCode) f.parsed.types.forEach { t -> owner.putIfAbsent(t.name, f.relative) }
        val counts = HashMap<String, Int>()
        for (f in files) {
            if (!f.isCode) continue
            val seen = HashSet<String>()
            IDENTIFIER.findAll(f.text).forEach { m ->
                val target = owner[m.value] ?: return@forEach
                if (target != f.relative && seen.add(target)) counts.merge(target, 1, Int::plus)
            }
        }
        return counts
    }

    private val BUILD_NAMES = setOf("build.gradle", "build.gradle.kts", "pom.xml")

    // ---------- Представление для модели ----------

    /** Факты в Markdown — для запросов к модели и для MCP `get_service_context`. */
    fun render(facts: ServiceFacts, scan: ServiceScan? = null): String = buildString {
        appendLine("# Сервис ${facts.name}")
        facts.buildTool?.let { appendLine("Сборка: $it") }
        if (facts.languages.isNotEmpty()) appendLine("Языки (файлов): " + facts.languages.entries.joinToString { "${it.key} ${it.value}" })
        if (facts.technologies.isNotEmpty()) appendLine("Технологии: " + facts.technologies.joinToString())
        facts.mainClass?.let { appendLine("Главный класс: $it") }
        if (facts.packages.isNotEmpty()) {
            appendLine("\n## Пакеты")
            facts.packages.forEach { p ->
                appendLine("- ${p.name}: ${p.files} файлов (" + p.kinds.entries.sortedByDescending { it.value }.joinToString { "${it.key.name.lowercase()} ${it.value}" } + ")")
            }
        }
        if (facts.typesByKind.isNotEmpty()) {
            appendLine("\n## Типы по видам")
            facts.typesByKind.entries.sortedBy { it.key.ordinal }.forEach { (k, v) -> appendLine("- ${k.name.lowercase()}: " + v.joinToString { it.substringAfterLast('.') }) }
        }
        if (facts.endpoints.isNotEmpty()) {
            appendLine("\n## HTTP-эндпоинты")
            facts.endpoints.forEach { appendLine("- ${it.method} ${it.path} → ${it.handler} (`${it.file}`)") }
        }
        if (facts.listeners.isNotEmpty()) {
            appendLine("\n## Обработчики сообщений")
            facts.listeners.forEach { appendLine("- $it") }
        }
        if (facts.scheduled.isNotEmpty()) {
            appendLine("\n## Плановые задачи")
            facts.scheduled.forEach { appendLine("- $it") }
        }
        if (facts.configFiles.isNotEmpty()) appendLine("\nКонфигурация: " + facts.configFiles.joinToString { "`$it`" })
        if (facts.migrations.isNotEmpty()) appendLine("Миграции: " + facts.migrations.joinToString { "`$it`" })
        appendLine("\n## Тесты")
        appendLine("Тестовых файлов: ${facts.testFiles}")
        if (facts.testAnnotations.isNotEmpty()) appendLine("Приёмы: " + facts.testAnnotations.entries.joinToString { "${it.key} (${it.value})" })
        if (scan != null) {
            appendLine("\n## Файлы")
            scan.files.filter { !it.file.isNote }.forEach { append("`").append(it.relative).append("` ") }
            appendLine()
        }
    }

    fun renderDependencies(facts: ServiceFacts): String = buildString {
        appendLine("## Зависимости (файл сборки → конфигурация: группа:артефакт:версия)")
        facts.dependencies.groupBy { it.configuration }.forEach { (conf, list) ->
            appendLine("$conf:")
            list.forEach { appendLine("- ${it.group}:${it.artifact}${it.version?.let { v -> ":$v" } ?: ""} (`${it.file}`)") }
        }
    }

    /** Карта репозитория: сигнатуры самых используемых типов в пределах [maxChars]. */
    fun repoMap(scan: ServiceScan, maxChars: Int): String {
        val sb = StringBuilder()
        val ordered = scan.mainCode.sortedWith(compareByDescending<ScannedFile> { scan.rankOf(it) }.thenBy { it.relative })
        for (f in ordered) {
            val block = buildString {
                append("`").append(f.relative).append("`")
                append(" (ссылок: ").append(scan.rankOf(f)).appendLine(")")
                f.parsed.types.forEach { t -> appendType(t) }
            }
            if (sb.length + block.length > maxChars) break
            sb.append(block).append('\n')
        }
        return sb.toString()
    }

    fun StringBuilder.appendType(t: TypeInfo) {
        val indent = if (t.outer != null) "    " else "  "
        append(indent).append(t.signature.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ").substringBefore("{").take(200)).append('\n')
        t.members.take(25).forEach { append(indent).append("  ").append(it).append('\n') }
    }

    /** Шапки типов файла: сигнатуры и члены без тел. */
    fun outline(f: ScannedFile): String = buildString {
        append("`").append(f.relative).appendLine("`")
        f.parsed.types.forEach { appendType(it) }
    }
}
