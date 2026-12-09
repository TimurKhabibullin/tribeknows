package dev.tribeknows.engine.generate

import dev.tribeknows.engine.SecretStore
import dev.tribeknows.engine.SettingsStore
import dev.tribeknows.engine.analysis.FactsCollector
import dev.tribeknows.engine.analysis.ScannedFile
import dev.tribeknows.engine.analysis.ServiceScan
import dev.tribeknows.engine.code.CodeChunker
import dev.tribeknows.engine.code.CodeFiles
import dev.tribeknows.engine.code.CodeLang
import dev.tribeknows.engine.db.Db
import dev.tribeknows.engine.history.HistoryStore
import dev.tribeknows.engine.registry.Registry
import dev.tribeknows.engine.registry.RegistryException
import dev.tribeknows.engine.search.SearchService
import dev.tribeknows.engine.search.WeightedScope
import dev.tribeknows.llm.LlmEvent
import dev.tribeknows.llm.LlmException
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.llm.LlmRequest
import dev.tribeknows.protocol.ChangeSet
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.FileAction
import dev.tribeknows.protocol.FileChange
import dev.tribeknows.protocol.GenerateEvent
import dev.tribeknows.protocol.GenerateRequest
import dev.tribeknows.protocol.GenerationKind
import dev.tribeknows.protocol.ModelRole
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.PlannedFile
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.ServiceNotes
import dev.tribeknows.protocol.SourceKind
import dev.tribeknows.protocol.SymbolKind
import dev.tribeknows.protocol.TokenUsage
import dev.tribeknows.protocol.UsedSource
import dev.tribeknows.protocol.UsedSourceKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

/**
 * Генерация кода (FR-7.1–7.7): тесты для класса, CRUD для сущности, свободный запрос и исправление
 * найденных проблем. Результат — набор изменений; на диск ядро ничего не пишет (FR-7.4).
 */
class CodeGenService(
    private val registry: Registry,
    private val settings: SettingsStore,
    private val secrets: SecretStore,
    private val gateway: LlmGateway,
    private val history: HistoryStore,
    private val search: SearchService,
    private val localOnly: (projectId: String?, serviceId: String?) -> Boolean,
) {
    /** Один файл плана и материалы именно для него (например, образец того же слоя у соседней сущности). */
    private class Step(val file: PlannedFile, val samples: List<ScannedFile> = emptyList(), val current: String? = null, val problems: List<String> = emptyList(), val api: String = "")

    private class Prepared(val title: String, val task: String, val steps: List<Step>, val shared: String, val used: List<UsedSource>)

    fun generate(request: GenerateRequest): Flow<GenerateEvent> = flow {
        val usage = UsageSum()
        try {
            val configured = settings.get().forRole(ModelRole.CODEGEN)
                ?: throw IllegalStateException("Модель не выбрана. Откройте Settings → Tools → TribeKnows.")
            val service = resolveService(request)
            if (!configured.provider.isLocal && localOnly(service.projectId, service.id)) {
                throw IllegalStateException("Для проекта включён режим «только локальные модели», а модель генерации — облачная (${configured.provider.name.lowercase()}).")
            }
            val model = withDefaults(configured)
            val budget = budgetChars(model)
            val scan = FactsCollector.scan(service, registry.nestedRoots(service))
            val ctx = GenContextBuilder(scan)
            val prepared = when (request.kind) {
                GenerationKind.TESTS -> tests(request, scan, ctx, budget)
                GenerationKind.CRUD -> crud(request, scan, ctx, budget)
                GenerationKind.FREE -> free(request, scan, ctx, budget, model, service, usage)
                GenerationKind.FIX -> fix(request, scan, ctx, budget)
                GenerationKind.AGENT -> throw IllegalArgumentException("Изменения агента создаются в чате, а не генерацией")
            }
            val id = Db.newId()
            emit(GenerateEvent.Started(id, prepared.title))
            emit(GenerateEvent.Context(prepared.used))
            emit(GenerateEvent.Planned(prepared.steps.map { it.file }))

            val checker = ReferenceCheck(scan)
            val imports = ImportFixer(scan)
            val done = ArrayList<FileChange>()
            for (step in prepared.steps) {
                val f = step.file
                emit(GenerateEvent.Progress("Пишу ${f.path}"))
                val lang = langOf(f.path)
                val material = Material(budget).apply {
                    text(prepared.shared)
                    files("Образец для этого файла", step.samples)
                    // Уже написанные файлы набора: следующий файл должен с ними сходиться (сервис вызывает репозиторий и т. п.)
                    generated(done)
                }.toString()
                val prompt = if (request.kind == GenerationKind.FIX) GenPrompts.fix(f.path, step.current.orEmpty(), step.problems, lang, material, step.api)
                else GenPrompts.file(prepared.task, prepared.steps.map { it.file }, f, step.current, material, lang)
                // Забытые импорты дописываются без модели — по тому, как их импортирует сам сервис
                var code = imports.fix(f.path, GenPrompts.extractCode(ask(model, service, prompt, GenPrompts.SYSTEM, usage)))
                // Самопроверка: вызовы несуществующих конструкторов и методов классов сервиса — один круг исправления
                // с настоящим API этих классов; остаётся вариант, где таких вызовов меньше
                val wrong = checker.api.check(f.path, code)
                if (wrong.isNotEmpty() && request.kind != GenerationKind.FIX) {
                    emit(GenerateEvent.Progress("Исправляю вызовы несуществующих методов в ${f.path.substringAfterLast('/')}: ${wrong.size}"))
                    // Короткий запрос: файл, проблемы и настоящий API. В полном контексте с образцами слабая модель его не замечает
                    val api = checker.api.describeMentioned(wrong, code)
                    val again = imports.fix(f.path, GenPrompts.extractCode(ask(model, service, GenPrompts.fix(f.path, code, wrong, lang, "", api), GenPrompts.SYSTEM, usage)))
                    if (again.isNotBlank() && checker.api.check(f.path, again).size < wrong.size) code = again
                }
                checker.addGenerated(f.path, code)
                val change = FileChange(f.path, scan.root.resolve(f.path).toString(), f.action, f.purpose, code)
                done += change
            }
            // Проверка после всех файлов: импорт класса, который появится в этом же наборе, — не ошибка
            val checked = done.map { it.copy(problems = checker.check(it.path, it.content)) }
            checked.forEach { emit(GenerateEvent.FileReady(it)) }
            val changeSet = ChangeSet(id, service.id, request.kind, prepared.title, checked, prepared.used, "${model.provider.name.lowercase()}:${model.model}")
            emit(GenerateEvent.Done(changeSet, usage.total()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmException) {
            emit(GenerateEvent.Error(e.message ?: "Ошибка модели"))
        } catch (e: Exception) {
            emit(GenerateEvent.Error(e.message ?: e.javaClass.simpleName))
        }
    }

    private fun resolveService(r: GenerateRequest): Service {
        r.serviceId?.let { return registry.service(it) ?: throw RegistryException("Сервис не найден") }
        val path = r.targetPath ?: r.previous?.serviceId?.let { return registry.service(it) ?: throw RegistryException("Сервис не найден") }
            ?: throw IllegalArgumentException("Укажите сервис или файл")
        return registry.resolveService(Path.of(path))
            ?: throw IllegalArgumentException("Файл $path не относится ни к одному сервису базы знаний. Добавьте проект: TribeKnows → «Инициализировать»")
    }

    // ---------- Сценарии ----------

    private fun tests(r: GenerateRequest, scan: ServiceScan, ctx: GenContextBuilder, budget: Int): Prepared {
        val target = ctx.target(Path.of(r.targetPath ?: throw IllegalArgumentException("Укажите класс для тестов")), r.targetText)
        val existing = ctx.existingTests(target).firstOrNull { !it.relative.endsWith("IT." + target.extension) }
        val path = existing?.relative ?: ctx.testPath(target)
        val what = r.method?.let { "метода `$it` класса `${target.name}`" } ?: "класса `${target.name}`"
        val purpose = if (existing != null) "добавить тесты $what, существующие тесты сохранить" else "тесты $what"
        val samples = ctx.testSamples(target)
        val deps = ctx.dependencies(target.text, setOf(target.relative))
        val notes = ctx.notes(listOf(ServiceNotes.TESTING, ServiceNotes.CODE_STYLE, ServiceNotes.GUIDELINES))
        val shared = Material(budget).apply {
            notes.forEach { (p, body) -> note(p, body) }
            text("## Тестируемый класс `${target.relative}`\n```${langName(target.lang)}\n${target.text.trimEnd()}\n```\n\n")
            outlines("Сигнатуры классов, которые он использует", deps)
            files("Образцы тестов этого сервиса", samples.map { it.file })
        }.toString()
        val task = buildString {
            append("Напиши тесты для $what (`${target.relative}`) в том виде, который принят в сервисе: те же фреймворки, моки, базовые классы и именование, что в образцах тестов. ")
            append("Покрой основные сценарии и ошибки.")
            r.instruction?.takeIf { it.isNotBlank() }?.let { append(" Пожелания: ").append(it) }
        }
        val used = notesUsed(notes) +
            UsedSource(UsedSourceKind.TARGET, target.relative, "тестируемый класс") +
            listOfNotNull(existing?.let { ctx.used(UsedSourceKind.SAMPLE, it, "существующий тест класса") }) +
            samples.map { ctx.used(UsedSourceKind.SAMPLE, it.file, it.reason) } +
            deps.map { ctx.used(UsedSourceKind.DEPENDENCY, it, "используется тестируемым классом") }
        val step = Step(PlannedFile(path, if (existing != null) FileAction.MODIFY else FileAction.CREATE, purpose), current = existing?.text)
        return Prepared("Тесты для ${target.name}", task, listOf(step), shared, used)
    }

    private fun crud(r: GenerateRequest, scan: ServiceScan, ctx: GenContextBuilder, budget: Int): Prepared {
        val target = ctx.target(Path.of(r.targetPath ?: throw IllegalArgumentException("Укажите класс сущности")), r.targetText)
        if (target.parsed.fileKind != SymbolKind.ENTITY) {
            throw IllegalArgumentException("${target.name} — не сущность (нет @Entity или @Table). Откройте класс сущности, для которой нужна CRUD-обвязка")
        }
        val layers = ctx.neighbourLayers(target)
            ?: throw IllegalStateException("В сервисе нет другой сущности с репозиторием, сервисом или контроллером — не по чему повторять слои")
        // Порядок слоёв: каждый следующий файл видит уже написанные (сервис — репозиторий, контроллер — сервис)
        val plan = (listOfNotNull(ctx.migrationPlan(target)) + ctx.crudPlan(target, layers)).sortedBy { (p, sample) -> layerOrder(p, sample) }
        if (plan.isEmpty()) throw IllegalStateException("У ${target.name} уже есть все слои, что и у ${layers.entity}")
        val neighbour = scan.mainCode.firstOrNull { f -> f.kind == SymbolKind.ENTITY && f.parsed.types.any { it.name == layers.entity } }
        val notes = ctx.notes(listOf(ServiceNotes.GUIDELINES, ServiceNotes.CODE_STYLE, ServiceNotes.TESTING, ServiceNotes.DOMAIN_MODEL), listOf(target.name, layers.entity))
        val shared = Material(budget).apply {
            notes.forEach { (p, body) -> note(p, body) }
            text("## Сущность `${target.relative}`\n```${langName(target.lang)}\n${target.text.trimEnd()}\n```\n\n")
            neighbour?.let { files("Соседняя сущность ${layers.entity} — образец", listOf(it)) }
            outlines("Слои ${layers.entity} (сигнатуры)", layers.files)
        }.toString()
        val task = "Создай CRUD-обвязку для сущности `${target.name}` — те же слои и в том же стиле, что у `${layers.entity}`. " +
            "Имена, пути, эндпоинты и таблицы — для ${target.name}." + (r.instruction?.takeIf { it.isNotBlank() }?.let { " Пожелания: $it" } ?: "")
        val used = notesUsed(notes) + UsedSource(UsedSourceKind.TARGET, target.relative, "сущность") +
            listOfNotNull(neighbour?.let { ctx.used(UsedSourceKind.SAMPLE, it, "соседняя сущность") }) +
            plan.map { (_, sample) -> ctx.used(UsedSourceKind.SAMPLE, sample, "образец слоя") }
        return Prepared("CRUD для ${target.name}", task, plan.map { (p, sample) -> Step(p, listOf(sample)) }, shared, used.distinctBy { it.path })
    }

    private suspend fun free(r: GenerateRequest, scan: ServiceScan, ctx: GenContextBuilder, budget: Int, model: ModelSettings, service: Service, usage: UsageSum): Prepared {
        val instruction = r.instruction?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("Опишите, что сгенерировать")
        // Образцы — файлы, которые находит поиск по запросу: соседний код того же назначения
        val hits = runCatching { search.search(instruction, listOf(WeightedScope(Scope.service(service.id), 1.0)), 12).hits }.getOrDefault(emptyList())
        val found = hits.filter { it.link.kind == SourceKind.CODE }.mapNotNull { h -> scan.file(h.link.title) }.filter { it.isCode }.distinctBy { it.relative }.take(3)
        val target = r.targetPath?.let { runCatching { ctx.target(Path.of(it), r.targetText) }.getOrNull() }
        val notes = ctx.notes(listOf(ServiceNotes.GUIDELINES, ServiceNotes.CODE_STYLE))
        val shared = Material(budget).apply {
            notes.forEach { (p, body) -> note(p, body) }
            target?.let { text("## Открытый файл `${it.relative}`\n```${langName(it.lang)}\n${it.text.trimEnd()}\n```\n\n") }
            files("Похожий код сервиса", found)
            text("## Карта сервиса\n" + FactsCollector.repoMap(scan, budget / 6) + "\n")
        }.toString()
        val planText = ask(model, service, GenPrompts.plan(instruction, shared), GenPrompts.PLAN_SYSTEM, usage)
        val plan = parsePlan(planText, scan)
        if (plan.isEmpty()) throw IllegalStateException("Модель не составила план изменений. Уточните запрос")
        val steps = plan.map { p ->
            val current = if (p.action == FileAction.MODIFY) {
                if (target != null && p.path == target.relative) target.text else Files.readString(scan.root.resolve(p.path))
            } else null
            Step(p, current = current)
        }
        val used = notesUsed(notes) + listOfNotNull(target?.let { UsedSource(UsedSourceKind.TARGET, it.relative, "открытый файл") }) +
            found.map { ctx.used(UsedSourceKind.SAMPLE, it, "похожий код") }
        return Prepared(instruction.take(80), instruction, steps, shared, used)
    }

    private fun fix(r: GenerateRequest, scan: ServiceScan, ctx: GenContextBuilder, budget: Int): Prepared {
        val previous = r.previous ?: throw IllegalArgumentException("Нет набора изменений для исправления")
        val byPath = r.problems.groupBy { it.path }
        val files = previous.files.filter { f -> byPath.containsKey(f.path) || f.problems.isNotEmpty() }
        if (files.isEmpty()) throw IllegalArgumentException("Нет проблем для исправления")
        val notes = ctx.notes(listOf(ServiceNotes.GUIDELINES, ServiceNotes.CODE_STYLE))
        val api = ProjectApi.of(scan)
        previous.files.forEach { api.addGenerated(it.path, it.content) }
        val steps = files.map { f ->
            val onDisk = scan.root.resolve(f.path).takeIf { Files.isRegularFile(it) }?.let { Files.readString(it) }
            val current = onDisk ?: f.content
            // Ошибки IDE и компилятора дополняются своей проверкой: она говорит не только «нет такого метода», но и что есть
            val problems = (byPath[f.path].orEmpty().map { p -> (p.line?.let { "строка $it: " } ?: "") + p.message } + f.problems + api.check(f.path, current)).distinct()
            val deps = ctx.dependencies(current, setOf(f.path))
            Step(PlannedFile(f.path, f.action, "исправить проблемы"), samples = deps, current = current, problems = problems, api = api.describeMentioned(problems, current))
        }
        val shared = Material(budget).apply { notes.forEach { (p, body) -> note(p, body) } }.toString()
        return Prepared("Исправление: ${previous.title}", "Исправь проблемы", steps, shared, notesUsed(notes))
    }

    private fun layerOrder(p: PlannedFile, sample: ScannedFile): Int = when {
        p.path.endsWith(".sql") -> 0
        sample.isTest -> 7
        else -> when (sample.kind) {
            SymbolKind.REPOSITORY -> 1
            SymbolKind.DTO -> 2
            SymbolKind.MAPPER -> 3
            SymbolKind.SERVICE -> 4
            SymbolKind.CONTROLLER -> 5
            else -> 6
        }
    }

    private fun notesUsed(notes: List<Pair<String, String>>) = notes.map { UsedSource(UsedSourceKind.NOTE, it.first, "заметка сервиса") }

    /** План свободного запроса: JSON-массив; пути вне сервиса и изменение несуществующих файлов отбрасываются. */
    private fun parsePlan(text: String, scan: ServiceScan): List<PlannedFile> {
        val json = Regex("\\[[\\s\\S]*]").find(text)?.value ?: return emptyList()
        val array = runCatching { Json.parseToJsonElement(json) as JsonArray }.getOrNull() ?: return emptyList()
        return array.mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val path = o["path"]?.jsonPrimitive?.contentOrNull?.trim()?.removePrefix("./")?.removePrefix("/") ?: return@mapNotNull null
            if (path.contains("..") || CodeFiles.langOf(path.substringAfterLast('/')) == null) return@mapNotNull null
            val exists = Files.isRegularFile(scan.root.resolve(path))
            val action = if (exists) FileAction.MODIFY else FileAction.CREATE
            PlannedFile(path, action, o["purpose"]?.jsonPrimitive?.contentOrNull ?: "")
        }.distinctBy { it.path }.take(8)
    }

    // ---------- Модель ----------

    private class UsageSum {
        var input = 0
        var output = 0
        fun total() = TokenUsage(input, output)
    }

    private suspend fun ask(model: ModelSettings, service: Service, prompt: String, system: String, usage: UsageSum): String {
        val answer = StringBuilder()
        var done: LlmEvent.Done? = null
        gateway.chatStream(LlmRequest(model, secrets.apiKey(model.provider), listOf(ChatMessage(ChatRole.USER, prompt)), system)).collect { e ->
            when (e) {
                is LlmEvent.Delta -> answer.append(e.text)
                is LlmEvent.Done -> done = e
                // Инструменты в этом запросе не передаются
                is LlmEvent.ToolCalls -> Unit
            }
        }
        done?.usage?.let { u ->
            usage.input += u.inputTokens ?: 0
            usage.output += u.outputTokens ?: 0
        }
        history.recordUsage(service.projectId, ModelRole.CODEGEN, done?.model ?: model.model, done?.usage?.inputTokens, done?.usage?.outputTokens)
        if (answer.isBlank()) throw IllegalStateException("Модель вернула пустой ответ")
        return answer.toString()
    }

    private fun withDefaults(model: ModelSettings) = model.copy(
        contextTokens = model.contextTokens ?: if (model.provider == ProviderKind.OLLAMA) LOCAL_CONTEXT else null,
        temperature = model.temperature ?: 0.1,
        maxOutputTokens = model.maxOutputTokens ?: 6000,
    )

    private fun budgetChars(model: ModelSettings): Int {
        val context = model.contextTokens ?: if (model.provider.isLocal) LOCAL_CONTEXT else CLOUD_CONTEXT
        return (context - OUTPUT_RESERVE).coerceIn(3_000, MAX_INPUT_TOKENS) * CHARS_PER_TOKEN
    }

    companion object {
        const val CHARS_PER_TOKEN = 3
        const val LOCAL_CONTEXT = 16_384
        const val CLOUD_CONTEXT = 128_000
        const val OUTPUT_RESERVE = 6_000
        const val MAX_INPUT_TOKENS = 30_000

        fun langOf(path: String): String = when (CodeFiles.langOf(path.substringAfterLast('/'))) {
            CodeLang.JAVA -> "java"
            CodeLang.KOTLIN -> "kotlin"
            CodeLang.SQL -> "sql"
            CodeLang.YAML -> "yaml"
            CodeLang.XML -> "xml"
            else -> ""
        }

        fun langName(lang: CodeLang) = lang.name.lowercase()
    }
}

/** Материалы запроса в пределах бюджета: раздел, который не помещается, обрезается или пропускается. */
internal class Material(private val budget: Int) {
    private val sb = StringBuilder()

    fun text(s: String) {
        val room = budget - sb.length
        if (room > 300) sb.append(if (s.length > room) s.take(room) + "\n…\n\n" else s)
    }

    fun note(path: String, body: String) = text("## Заметка `$path`\n$body\n\n")

    fun files(title: String, files: List<ScannedFile>) {
        if (files.isEmpty()) return
        text("## $title\n\n")
        for (f in files) {
            val room = budget - sb.length
            if (room < 800) break
            val body = f.text.trimEnd().let { if (it.length > room - 200) it.take(room - 200) + "\n// … обрезано" else it }
            sb.append("`").append(f.relative).append("`\n```").append(CodeGenService.langOf(f.relative)).append('\n').append(body).append("\n```\n\n")
        }
    }

    fun outlines(title: String, files: List<ScannedFile>) {
        if (files.isEmpty()) return
        text("## $title\n\n" + files.joinToString("\n") { GenContextBuilder.outline(it) } + "\n")
    }

    /** Уже сгенерированные файлы набора — целиком, пока помещаются. */
    fun generated(done: List<FileChange>) {
        if (done.isEmpty()) return
        text("## Уже написанные файлы этого набора\n\n")
        for (c in done) {
            val room = budget - sb.length
            if (room < 800) break
            sb.append("`").append(c.path).append("`\n```").append(CodeGenService.langOf(c.path)).append('\n')
                .append(c.content.trimEnd().take(room - 200)).append("\n```\n\n")
        }
    }

    override fun toString() = sb.toString()
}

/**
 * Предварительная проверка без записи на диск (FR-7.6): импорты из пакетов сервиса должны вести
 * на существующие классы — свои или созданные этим же набором. Остальное проверит IDE после применения.
 */
internal class ReferenceCheck(scan: ServiceScan) {
    /** Конструкторы и методы классов сервиса — для проверки вызовов. */
    val api = ProjectApi.of(scan)
    private val chunker = CodeChunker({ it.length / 3 + 1 }, maxTokens = 512)
    private val known = HashSet<String>()
    private val packages = HashSet<String>()
    private val root: String

    init {
        scan.code.forEach { f -> f.parsed.types.forEach { known += it.qualifiedName }; f.parsed.packageName?.let { packages += it } }
        val pkgs = scan.mainCode.mapNotNull { it.parsed.packageName }.distinct()
        root = pkgs.reduceOrNull { a, b -> a.split('.').zip(b.split('.')).takeWhile { it.first == it.second }.joinToString(".") { it.first } }.orEmpty()
    }

    fun addGenerated(path: String, code: String) {
        val lang = CodeFiles.langOf(path.substringAfterLast('/')) ?: return
        if (lang != CodeLang.JAVA && lang != CodeLang.KOTLIN) return
        val parsed = runCatching { chunker.chunk(path, lang, code) }.getOrNull() ?: return
        api.add(parsed, lang)
        parsed.types.forEach { known += it.qualifiedName }
        parsed.packageName?.let { packages += it }
    }

    fun check(path: String, code: String): List<String> {
        if (root.isEmpty()) return emptyList()
        val lang = CodeFiles.langOf(path.substringAfterLast('/'))
        if (lang != CodeLang.JAVA && lang != CodeLang.KOTLIN) return emptyList()
        return IMPORT.findAll(code).mapNotNull { m ->
            val name = m.groupValues[2].trim().removeSuffix(";").trim()
            if (!name.startsWith("$root.")) return@mapNotNull null
            val ok = if (name.endsWith(".*")) {
                val p = name.removeSuffix(".*")
                p in packages || p in known
            } else {
                // `import static a.b.C.method` и `import a.b.C.Inner`: достаточно, чтобы существовал класс-владелец
                val parts = name.split('.')
                (parts.size downTo 2).any { n -> parts.take(n).joinToString(".") in known }
            }
            if (ok) null else "Импорт `$name`: такого класса в сервисе нет"
        }.distinct().toList() + api.check(path, code)
    }

    companion object {
        private val IMPORT = Regex("(?m)^\\s*import\\s+(static\\s+)?([\\w.*]+)\\s*;?")
    }
}
