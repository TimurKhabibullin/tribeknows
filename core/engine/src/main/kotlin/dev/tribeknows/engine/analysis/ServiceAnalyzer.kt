package dev.tribeknows.engine.analysis

import dev.tribeknows.engine.EventBus
import dev.tribeknows.engine.SecretStore
import dev.tribeknows.engine.SettingsStore
import dev.tribeknows.engine.code.CodeIndexer
import dev.tribeknows.engine.db.Db
import dev.tribeknows.engine.history.HistoryStore
import dev.tribeknows.engine.ingest.Ingestion
import dev.tribeknows.engine.ingest.SourceStore
import dev.tribeknows.engine.registry.Registry
import dev.tribeknows.engine.registry.RegistryException
import dev.tribeknows.llm.LlmEvent
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.llm.LlmRequest
import dev.tribeknows.protocol.AnalysisEstimate
import dev.tribeknows.protocol.AnalysisResult
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.CoreEvent
import dev.tribeknows.protocol.Job
import dev.tribeknows.protocol.JobState
import dev.tribeknows.protocol.JobType
import dev.tribeknows.protocol.ModelRole
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.NoteInfo
import dev.tribeknows.protocol.NoteStatus
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.ServiceFacts
import dev.tribeknows.protocol.ServiceNotes
import dev.tribeknows.protocol.SymbolKind
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Анализ сервиса (FR-3.1–3.7): сначала факты без модели, затем сводки по частям сервиса,
 * затем по запросу на каждую из семи заметок. Части подбираются под контекст модели анализа,
 * поэтому работает и на локальной модели (FR-3.6).
 */
class ServiceAnalyzer(
    private val registry: Registry,
    private val settings: SettingsStore,
    private val secrets: SecretStore,
    private val gateway: LlmGateway,
    private val history: HistoryStore,
    private val code: CodeIndexer,
    private val events: EventBus,
    private val jobs: SourceStore,
    private val queue: Ingestion,
) {
    private val log = LoggerFactory.getLogger(ServiceAnalyzer::class.java)
    private val requested = ConcurrentHashMap<String, List<String>>()

    init {
        queue.registerHandler(JobType.ANALYZE, ::process)
    }

    fun facts(serviceId: String): ServiceFacts = service(serviceId).let { FactsCollector.scan(it, registry.nestedRoots(it)) }.facts

    fun notes(serviceId: String): List<NoteInfo> {
        val root = Path.of(service(serviceId).rootPath)
        val known = ServiceNotes.ALL.mapNotNull { NoteFiles.info(root, it) }
        // Свои заметки пользователя в `.tribe/` и `.tribe/notes/` тоже показываются
        val dir = root.resolve(NoteFiles.DIR)
        val custom = if (Files.isDirectory(dir)) Files.walk(dir, 2).use { s ->
            s.filter { Files.isRegularFile(it) && it.toString().endsWith(".md") && !it.toString().contains("/${NoteFiles.PROPOSED_DIR}/") }
                .map { it }.toList()
        } else emptyList()
        val extra = custom.filter { p -> known.none { it.path == p.toString() } }.map { p ->
            NoteInfo(dir.relativize(p).toString().removeSuffix(".md"), p.toString(), NoteFiles.status(Files.readString(p)))
        }
        return known + extra.sortedBy { it.name }
    }

    fun accept(serviceId: String, name: String): NoteInfo? {
        val service = service(serviceId)
        val root = Path.of(service.rootPath)
        val path = NoteFiles.accept(root, name) ?: return null
        code.sync(serviceId, listOf(path.toString()))
        return NoteFiles.info(root, name)
    }

    fun reject(serviceId: String, name: String): Boolean = NoteFiles.reject(Path.of(service(serviceId).rootPath), name)

    // ---------- Оценка ----------

    fun estimate(serviceId: String, notes: List<String> = ServiceNotes.ALL): AnalysisEstimate {
        val service = service(serviceId)
        val model = settings.get().forRole(ModelRole.ANALYSIS)
        val scan = FactsCollector.scan(service, registry.nestedRoots(service))
        val budget = budgetChars(model)
        val parts = parts(scan, budget)
        val noteInputs = notes.sumOf { material(it, scan, emptyList(), budget).length + 1500 }
        val root = Path.of(service.rootPath)
        return AnalysisEstimate(
            serviceId = serviceId,
            files = scan.files.count { !it.file.isNote },
            lines = scan.files.filter { !it.file.isNote }.sumOf { it.lines },
            packages = scan.facts.packages.size,
            llmCalls = parts.size + notes.size,
            inputTokens = (parts.sumOf { it.length + 800 } + noteInputs + parts.size * SUMMARY_CHARS * notes.size / 2) / CHARS_PER_TOKEN,
            outputTokens = parts.size * 700 + notes.size * 1500,
            model = model?.let { "${it.provider.name.lowercase()}:${it.model}" },
            cloud = model != null && !model.provider.isLocal,
            editedNotes = notes.filter { !NoteFiles.canOverwrite(root, it) },
            blockedReason = blockedReason(service, model),
        )
    }

    private fun blockedReason(service: Service, model: ModelSettings?): String? = when {
        model == null -> "Модель анализа не выбрана. Откройте Settings → Tools → TribeKnows."
        !model.provider.isLocal && registry.project(service.projectId)?.localOnly == true ->
            "Для проекта включён режим «только локальные модели», а модель анализа — облачная (${model.provider.name.lowercase()})."
        !model.provider.isLocal && secrets.apiKey(model.provider).isNullOrBlank() -> "Не задан ключ API для ${model.provider.name.lowercase()}."
        !Files.isDirectory(Path.of(service.rootPath)) -> "Папка сервиса не найдена: ${service.rootPath}"
        else -> null
    }

    fun start(serviceId: String, notes: List<String> = ServiceNotes.ALL): Job {
        val service = service(serviceId)
        val unknown = notes.filter { it !in ServiceNotes.ALL }
        if (unknown.isNotEmpty()) throw IllegalArgumentException("Неизвестные заметки: ${unknown.joinToString()}")
        blockedReason(service, settings.get().forRole(ModelRole.ANALYSIS))?.let { throw IllegalStateException(it) }
        val now = System.currentTimeMillis()
        val job = Job(Db.newId(), JobType.ANALYZE, Scope.service(serviceId), "Анализ сервиса ${service.name}", JobState.QUEUED, 0, 0, 0, null, now, now)
        requested[job.id] = notes.ifEmpty { ServiceNotes.ALL }
        return queue.enqueue(job)
    }

    // ---------- Выполнение ----------

    private suspend fun process(initial: Job) {
        val serviceId = initial.scope?.id ?: return
        val notes = requested.remove(initial.id) ?: ServiceNotes.ALL
        var job = queue.emit(jobs.saveJob(initial.copy(state = JobState.RUNNING, current = "Сбор фактов")))
        var result = AnalysisResult(serviceId)
        try {
            val service = service(serviceId)
            val configured = settings.get().forRole(ModelRole.ANALYSIS)
            blockedReason(service, configured)?.let { throw IllegalStateException(it) }
            val model = withContext(configured!!)
            val scan = FactsCollector.scan(service, registry.nestedRoots(service))
            val budget = budgetChars(model)
            val parts = parts(scan, budget)
            job = queue.emit(jobs.saveJob(job.copy(total = parts.size + notes.size)))
            val checker = RefChecker(scan.files.map { it.relative })

            // 1. Сводки по частям сервиса
            val summaries = ArrayList<String>()
            for ((i, part) in parts.withIndex()) {
                if (cancelled(job)) return
                queue.awaitResumed()
                job = queue.emit(jobs.saveJob(current(job).copy(current = "Сводка: часть ${i + 1} из ${parts.size}")))
                val text = ask(model, service, AnalysisPrompts.summary(service.name, i + 1, parts.size, part))
                summaries += checker.check(text, linkPrefix = null).text
                job = queue.emit(jobs.saveJob(current(job).let { it.copy(done = it.done + 1) }))
            }

            // 2. Заметки
            val root = Path.of(service.rootPath)
            registry.ensureNotesDir(service)
            val written = ArrayList<String>()
            val proposed = ArrayList<String>()
            var removed = 0
            val modelId = "${model.provider.name.lowercase()}:${model.model}"
            for (name in notes) {
                if (cancelled(job)) return
                queue.awaitResumed()
                job = queue.emit(jobs.saveJob(current(job).copy(current = "Заметка: ${ServiceNotes.title(name)}")))
                val raw = ask(model, service, AnalysisPrompts.note(name, service.name, material(name, scan, summaries, budget)))
                val checked = checker.check(stripFence(raw))
                removed += checked.removedLines
                val w = NoteFiles.write(root, name, NoteFiles.compose(checked.text, modelId))
                if (w.proposed) proposed += name else written += name
                job = queue.emit(jobs.saveJob(current(job).let { it.copy(done = it.done + 1) }))
            }
            // Заметки сразу попадают в поиск (FR-3.4)
            code.sync(serviceId, written.map { NoteFiles.notePath(root, it).toString() })
            result = AnalysisResult(serviceId, written, proposed, removed)
            val summary = buildString {
                append("Заметок: ${written.size}")
                if (proposed.isNotEmpty()) append(", на подтверждение: ${proposed.size}")
                if (removed > 0) append(", удалено утверждений с выдуманными ссылками: $removed")
            }
            queue.emit(jobs.saveJob(current(job).copy(state = JobState.DONE, current = summary)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Анализ сервиса {} не выполнен: {}", serviceId, e.message)
            result = AnalysisResult(serviceId, error = e.message ?: e.javaClass.simpleName)
            queue.emit(jobs.saveJob(current(job).copy(state = JobState.FAILED, current = result.error!!.take(300))))
        } finally {
            events.emit(CoreEvent.AnalysisFinished(result))
        }
    }

    private fun current(job: Job) = jobs.job(job.id) ?: job

    private fun cancelled(job: Job) = jobs.job(job.id)?.state == JobState.CANCELLED

    /** Модель целиком отвечает одним текстом; ответ в блоке ```markdown разворачивается. */
    private fun stripFence(text: String): String {
        val t = text.trim()
        val m = Regex("^```(?:markdown|md)?\\s*\\n([\\s\\S]*?)\\n```$").find(t)
        return m?.groupValues?.get(1) ?: t
    }

    private suspend fun ask(model: ModelSettings, service: Service, prompt: String): String {
        val answer = StringBuilder()
        var done: LlmEvent.Done? = null
        gateway.chatStream(LlmRequest(model, secrets.apiKey(model.provider), listOf(ChatMessage(ChatRole.USER, prompt)), AnalysisPrompts.SYSTEM))
            .collect { e ->
                when (e) {
                    is LlmEvent.Delta -> answer.append(e.text)
                    is LlmEvent.Done -> done = e
                    // Инструменты в этом запросе не передаются
                    is LlmEvent.ToolCalls -> Unit
                }
            }
        history.recordUsage(service.projectId, ModelRole.ANALYSIS, done?.model ?: model.model, done?.usage?.inputTokens, done?.usage?.outputTokens)
        if (answer.isBlank()) throw IllegalStateException("Модель вернула пустой ответ")
        return answer.toString()
    }

    // ---------- Части и материалы ----------

    /**
     * Сколько символов кода помещается в один запрос. У локальной модели контекст маленький, у облачной
     * ограничиваемся разумным объёмом: больше контекста — дороже и не обязательно лучше.
     */
    private fun budgetChars(model: ModelSettings?): Int {
        val context = model?.contextTokens ?: if (model?.provider?.isLocal != false) LOCAL_CONTEXT else CLOUD_CONTEXT
        val input = (context - OUTPUT_RESERVE).coerceIn(2_000, MAX_INPUT_TOKENS)
        return input * CHARS_PER_TOKEN
    }

    /** Модель анализа с контекстом: Ollama иначе обрежет запрос, а температура пониже — меньше фантазий. */
    private fun withContext(model: ModelSettings): ModelSettings = model.copy(
        contextTokens = model.contextTokens ?: if (model.provider == ProviderKind.OLLAMA) LOCAL_CONTEXT else null,
        temperature = model.temperature ?: 0.2,
        maxOutputTokens = model.maxOutputTokens ?: 3000,
    )

    /** Части сервиса для сводок: пакеты по порядку, пока шапки и образцы помещаются в бюджет. */
    private fun parts(scan: ServiceScan, budget: Int): List<String> {
        val limit = (budget * 0.85).toInt()
        val byPackage = scan.code.groupBy { if (it.isTest) "тесты" else it.parsed.packageName ?: "(без пакета)" }.toSortedMap()
        val out = ArrayList<String>()
        val current = StringBuilder()
        val currentFiles = ArrayList<ScannedFile>()
        fun flush() {
            if (currentFiles.isEmpty()) return
            // Образцы: самые используемые файлы части целиком
            val samples = StringBuilder()
            for (f in currentFiles.sortedByDescending { scan.rankOf(it) }.take(2)) {
                val block = fence(f, limit / 3)
                if (current.length + samples.length + block.length <= limit) samples.append(block)
            }
            out += "## Шапки классов\n\n$current\n## Файлы целиком\n\n$samples"
            current.clear()
            currentFiles.clear()
        }
        for ((pkg, files) in byPackage) {
            for (f in files) {
                val outline = FactsCollector.outline(f)
                if (current.length + outline.length > limit * 2 / 3 && currentFiles.isNotEmpty()) flush()
                if (current.isEmpty() || !current.contains("### $pkg\n")) current.append("### ").append(pkg).append('\n')
                current.append(outline.take(limit / 2)).append('\n')
                currentFiles += f
            }
        }
        flush()
        return out
    }

    private fun fence(f: ScannedFile, maxChars: Int): String {
        val lang = f.file.lang.name.lowercase()
        val body = maskSecrets(f.text).let { if (it.length > maxChars) it.take(maxChars) + "\n// … файл обрезан" else it }
        return "`${f.relative}`\n```$lang\n$body\n```\n\n"
    }

    /** Значения паролей и ключей в конфигурации не уходят модели. */
    private fun maskSecrets(text: String): String =
        SECRET_LINE.replace(text) { m -> m.groupValues[1] + "***" }

    /** Материалы заметки: факты, сводки и образцы, подобранные под тему, в пределах бюджета. */
    internal fun material(name: String, scan: ServiceScan, summaries: List<String>, budget: Int): String {
        val facts = scan.facts
        val m = Material(budget)
        val summaryText = summaries.joinToString("\n\n")
        when (name) {
            ServiceNotes.ARCHITECTURE -> {
                m.add("Факты о сервисе", FactsCollector.render(facts))
                m.add("Сводки по частям сервиса", summaryText)
                m.add("Карта репозитория (самые используемые типы)", FactsCollector.repoMap(scan, budget / 4))
                m.files("Образцы", scan.samples(SymbolKind.APPLICATION, 1) + scan.samples(SymbolKind.CONTROLLER, 1) + scan.samples(SymbolKind.SERVICE, 1))
            }
            ServiceNotes.GUIDELINES -> {
                m.add("Технологии", facts.technologies.joinToString())
                m.add("Сводки по частям сервиса", summaryText)
                m.files(
                    "Образцы",
                    scan.samples(SymbolKind.SERVICE, 2) + scan.samples(SymbolKind.CONTROLLER, 1) + scan.samples(SymbolKind.ERROR_HANDLER, 1) +
                        scan.samples(SymbolKind.EXCEPTION, 1) + scan.samples(SymbolKind.MAPPER, 1) + scan.samples(SymbolKind.LISTENER, 1),
                )
            }
            ServiceNotes.CODE_STYLE -> {
                m.add("Языки и технологии", facts.languages.entries.joinToString { "${it.key}: ${it.value} файлов" } + "\n" + facts.technologies.joinToString())
                m.files(
                    "Образцы разных видов",
                    scan.samples(SymbolKind.SERVICE, 1) + scan.samples(SymbolKind.CONTROLLER, 1) + scan.samples(SymbolKind.ENTITY, 1) +
                        scan.samples(SymbolKind.DTO, 1) + scan.samples(SymbolKind.TEST, 1, scan.tests),
                )
                m.add("Шапки остальных классов", scan.mainCode.sortedByDescending { scan.rankOf(it) }.joinToString("\n") { FactsCollector.outline(it) })
            }
            ServiceNotes.LIBRARIES -> {
                m.add("Технологии", facts.technologies.joinToString())
                m.add("Зависимости", FactsCollector.renderDependencies(facts))
                m.add("Где используются (пакет импорта → файлы)", importUsage(scan))
                m.files("Файлы сборки", scan.files.filter { it.kind == SymbolKind.BUILD })
            }
            ServiceNotes.DOMAIN_MODEL -> {
                m.files("Сущности", scan.samples(SymbolKind.ENTITY, 20))
                m.add("Сводки по частям сервиса", summaryText)
                m.files("Миграции", scan.files.filter { it.kind == SymbolKind.MIGRATION }.take(5))
                m.add("DTO и перечисления (шапки)", scan.mainCode.filter { it.kind == SymbolKind.DTO || it.parsed.types.any { t -> t.keyword.contains("enum") } }
                    .joinToString("\n") { FactsCollector.outline(it) })
            }
            ServiceNotes.TESTING -> {
                m.add("Факты о тестах", "Тестовых файлов: ${facts.testFiles}\n" + facts.testAnnotations.entries.joinToString("\n") { "- ${it.key}: ${it.value}" })
                m.add("Импорты в тестах (пакет → число тестов)", scan.tests.flatMap { t -> t.parsed.imports.map { it.split('.').take(3).joinToString(".") }.distinct() }
                    .filter { !it.startsWith("java.") && !it.startsWith("kotlin.") }.groupingBy { it }.eachCount()
                    .entries.sortedByDescending { it.value }.joinToString("\n") { "- ${it.key}: ${it.value}" })
                m.add("Тестовые зависимости", facts.dependencies.filter { it.configuration.contains("test", ignoreCase = true) }
                    .joinToString("\n") { "- ${it.group}:${it.artifact}${it.version?.let { v -> ":$v" } ?: ""}" })
                m.files("Тесты", scan.tests.sortedWith(compareByDescending<ScannedFile> { testVariety(it) }.thenByDescending { it.lines }).take(4))
                m.add("Шапки остальных тестов", scan.tests.joinToString("\n") { FactsCollector.outline(it) })
            }
            ServiceNotes.INTEGRATIONS -> {
                m.add("Эндпоинты и обработчики", FactsCollector.render(facts.copy(packages = emptyList(), typesByKind = emptyMap())))
                m.files(
                    "Клиенты, публикация и приём сообщений",
                    scan.samples(SymbolKind.CLIENT, 5) + scan.samples(SymbolKind.LISTENER, 5) +
                        scan.mainCode.filter { f -> OUTBOUND.containsMatchIn(f.text) && f.kind != SymbolKind.CLIENT && f.kind != SymbolKind.LISTENER }.take(5),
                )
                m.files("Конфигурация", scan.files.filter { it.kind == SymbolKind.CONFIG && !it.isTest }.take(4))
                m.add("Сводки по частям сервиса", summaryText)
            }
        }
        return m.toString()
    }

    private fun testVariety(f: ScannedFile): Int = listOf("@SpringBootTest", "@WebMvcTest", "@DataJpaTest", "MockitoExtension", "mockk", "Testcontainers")
        .count { f.text.contains(it) }

    private fun importUsage(scan: ServiceScan): String {
        val byPrefix = HashMap<String, MutableList<String>>()
        for (f in scan.code) {
            for (imp in f.parsed.imports) {
                val parts = imp.split('.')
                if (parts.size < 3 || imp.startsWith("java.") || imp.startsWith("javax.") || imp.startsWith("kotlin.")) continue
                val own = f.parsed.packageName?.split('.')?.take(2)?.joinToString(".")
                val prefix = parts.take(3).joinToString(".")
                if (own != null && prefix.startsWith(own)) continue
                byPrefix.getOrPut(prefix) { ArrayList() }.let { if (f.relative !in it) it += f.relative }
            }
        }
        return byPrefix.entries.sortedByDescending { it.value.size }.take(40).joinToString("\n") { (p, files) ->
            "- $p (${files.size}): " + files.take(3).joinToString { "`$it`" }
        }
    }

    /** Сборка материалов с бюджетом: раздел, не помещающийся целиком, обрезается. */
    private inner class Material(private val budget: Int) {
        private val sb = StringBuilder()

        fun add(title: String, text: String) {
            if (text.isBlank()) return
            val room = budget - sb.length - title.length - 10
            if (room < 200) return
            sb.append("## ").append(title).append("\n\n").append(if (text.length > room) text.take(room) + "\n…" else text).append("\n\n")
        }

        fun files(title: String, files: List<ScannedFile>) {
            val unique = files.distinctBy { it.relative }
            if (unique.isEmpty()) return
            sb.append("## ").append(title).append("\n\n")
            for (f in unique) {
                val room = budget - sb.length
                if (room < 500) break
                sb.append(fence(f, minOf(room - 100, budget / 4)))
            }
        }

        override fun toString() = sb.toString()
    }

    private fun service(id: String): Service = registry.service(id) ?: throw RegistryException("Сервис не найден")

    companion object {
        const val CHARS_PER_TOKEN = 3
        const val LOCAL_CONTEXT = 16_384
        const val CLOUD_CONTEXT = 128_000
        const val OUTPUT_RESERVE = 3_500
        /** Предел запроса даже для больших моделей: сводки по частям дешевле одного огромного запроса. */
        const val MAX_INPUT_TOKENS = 24_000
        private const val SUMMARY_CHARS = 2_000
        private val SECRET_LINE = Regex("""(?im)^(\s*[\w.-]*(?:password|passwd|secret|token|api[-_]?key|credentials?)[\w.-]*\s*[:=]\s*).+$""")
        private val OUTBOUND = Regex("""KafkaTemplate|RabbitTemplate|WebClient|RestTemplate|RestClient|JmsTemplate|StreamBridge""")

        fun isEdited(status: NoteStatus) = status != NoteStatus.GENERATED
    }
}
