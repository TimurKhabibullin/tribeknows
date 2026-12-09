package dev.tribeknows.server

import dev.tribeknows.engine.Engine
import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.JobState
import dev.tribeknows.protocol.KnowledgePaths
import dev.tribeknows.protocol.Project
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.SourceStatus
import io.ktor.server.application.Application
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStatelessStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Path

class McpUserError(message: String) : RuntimeException(message)

/**
 * MCP-сервер для внешних агентов (FR-8.1): тонкий адаптер над теми же сервисами ядра.
 * Транспорт — Streamable HTTP без сессий на `/mcp`; доступ — по тому же токену, что и внутренний API.
 */
fun Application.mcpModule(engine: Engine, version: String) {
    mcpStatelessStreamableHttp(path = KnowledgePaths.MCP, enableDnsRebindingProtection = false) { tribeMcpServer(engine, version) }
}

fun tribeMcpServer(engine: Engine, version: String): Server {
    val server = Server(
        Implementation("tribeknows", version, "TribeKnows", null, null),
        ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
    )
    val tools = McpTools(engine)

    fun tool(name: String, description: String, schema: ToolSchema, handler: suspend (JsonObject) -> String) {
        server.addTool(name, description, schema) { request ->
            try {
                CallToolResult(listOf(TextContent(handler(request.arguments ?: JsonObject(emptyMap())), null, null)), false, null, null)
            } catch (e: McpUserError) {
                CallToolResult(listOf(TextContent(e.message ?: "Ошибка", null, null)), true, null, null)
            } catch (e: Exception) {
                CallToolResult(listOf(TextContent("Ошибка TribeKnows: ${e.message ?: e.javaClass.simpleName}", null, null)), true, null, null)
            }
        }
    }

    tool("list_projects", "Проекты и сервисы в базе знаний TribeKnows, с количеством документов.", schema()) { tools.listProjects() }
    tool(
        "list_services",
        "Сервисы проекта TribeKnows: имя, папка, тип (репозиторий или модуль) и связи между ними: HTTP-вызовы, топики, очереди, gRPC, общие библиотеки.",
        schema(props = mapOf("project" to str("Имя или идентификатор проекта; если не указан — по рабочему каталогу"), CWD)),
    ) { a -> tools.listServices(a) }
    tool(
        "search_knowledge",
        "Поиск фрагментов в базе знаний проекта: документация, регламенты, заметки сервиса и его код. Возвращает текст фрагментов и точные источники (файл и строка, страница, раздел). " +
            "Область по умолчанию — сервис по рабочему каталогу, общие документы его проекта и связанные с ним сервисы (их фрагменты помечены именем сервиса).",
        schema(
            props = mapOf(
                "query" to str("Что искать, своими словами или по точному идентификатору"),
                "project" to str("Имя или идентификатор проекта"),
                "service" to str("Имя или идентификатор сервиса"),
                "limit" to int("Сколько фрагментов вернуть, по умолчанию 8"),
                CWD,
            ),
            required = listOf("query"),
        ),
    ) { a -> tools.search(a) }
    tool(
        "ask",
        "Готовый ответ на вопрос по базе знаний проекта со ссылками на источники. Использует модель, выбранную в настройках TribeKnows. " +
            "Если в базе нет ответа, прямо сообщает об этом.",
        schema(
            props = mapOf(
                "question" to str("Вопрос"),
                "project" to str("Имя или идентификатор проекта"),
                "service" to str("Имя или идентификатор сервиса"),
                CWD,
            ),
            required = listOf("question"),
        ),
    ) { a -> tools.ask(a) }
    tool(
        "add_document",
        "Загрузить документы в базу знаний: PDF, DOC/DOCX, HTML, MHTML, webarchive, Markdown, TXT. Загрузка идёт в фоне; статус — ingestion_status.",
        schema(
            props = mapOf(
                "paths" to buildJsonObject { put("type", "array"); putJsonObject("items") { put("type", "string") }; put("description", "Абсолютные пути к файлам или папкам") },
                "project" to str("Имя или идентификатор проекта"),
                "service" to str("Имя или идентификатор сервиса; без него документы попадают в общие документы проекта"),
                CWD,
            ),
            required = listOf("paths"),
        ),
    ) { a -> tools.addDocuments(a) }
    tool(
        "ingestion_status",
        "Состояние загрузки документов: активные задачи и файлы с ошибками.",
        schema(props = mapOf("project" to str("Имя или идентификатор проекта"), CWD)),
    ) { a -> tools.status(a) }

    tool(
        "get_guidelines",
        "Заметки сервиса о принятых в нём подходах: архитектура, гайдлайны, стиль кода, библиотеки, доменная модель, тестирование, интеграции. " +
            "Без topic — все заметки целиком; с topic — только относящиеся к теме фрагменты. Используй перед тем, как писать код в этом сервисе.",
        schema(
            props = mapOf(
                "topic" to str("Тема, например «обработка ошибок» или «тесты контроллеров»"),
                "service" to str("Имя или идентификатор сервиса"),
                "project" to str("Имя или идентификатор проекта"),
                CWD,
            ),
        ),
    ) { a -> tools.guidelines(a) }
    tool(
        "get_service_context",
        "Сводка сервиса: назначение и архитектура, стек и версии, пакеты, HTTP-эндпоинты, обработчики сообщений, тесты, состояние индекса кода.",
        schema(props = mapOf("service" to str("Имя или идентификатор сервиса"), "project" to str("Имя или идентификатор проекта"), CWD)),
    ) { a -> tools.serviceContext(a) }
    val target = "path" to str("Абсолютный путь к файлу класса (для тестов) или сущности (для CRUD)")
    tool(
        "generate_tests",
        "Сгенерировать тесты для класса в стиле сервиса: те же фреймворки, моки и именование, что в существующих тестах. " +
            "Возвращает набор изменений (путь и полный текст файла), на диск ничего не пишет.",
        schema(props = mapOf(target, "method" to str("Метод, для которого нужны тесты; без него — весь класс"), "instruction" to str("Пожелания"), CWD), required = listOf("path")),
    ) { a -> tools.generate(a, dev.tribeknows.protocol.GenerationKind.TESTS) }
    tool(
        "generate_crud",
        "Сгенерировать CRUD-обвязку для сущности: только те слои, что есть у соседней сущности сервиса (репозиторий, сервис, DTO, маппер, контроллер, миграция, тесты). " +
            "Возвращает набор изменений, на диск ничего не пишет.",
        schema(props = mapOf(target, "instruction" to str("Пожелания"), CWD), required = listOf("path")),
    ) { a -> tools.generate(a, dev.tribeknows.protocol.GenerationKind.CRUD) }
    tool(
        "generate_code",
        "Сгенерировать код по свободному запросу в стиле сервиса, с опорой на его заметки и похожий код. Возвращает набор изменений, на диск ничего не пишет.",
        schema(props = mapOf("instruction" to str("Что сгенерировать"), "path" to str("Открытый файл, если запрос о нём"), "service" to str("Имя или идентификатор сервиса"), CWD), required = listOf("instruction")),
    ) { a -> tools.generate(a, dev.tribeknows.protocol.GenerationKind.FREE) }
    tool(
        "reindex",
        "Переиндексировать код сервиса с нуля или один документ базы знаний (по идентификатору источника).",
        schema(props = mapOf("service" to str("Имя или идентификатор сервиса"), "source" to str("Идентификатор документа"), "project" to str("Имя или идентификатор проекта"), CWD)),
    ) { a -> tools.reindex(a) }

    return server
}

private val CWD = "cwd" to str("Рабочий каталог клиента: по нему определяется сервис (подставляется посредником tribe mcp)")

private fun str(description: String) = buildJsonObject { put("type", "string"); put("description", description) }
private fun int(description: String) = buildJsonObject { put("type", "integer"); put("description", description) }
private fun schema(props: Map<String, JsonObject> = emptyMap(), required: List<String> = emptyList()) =
    ToolSchema(properties = JsonObject(props), required = required)

/** Логика инструментов отдельно от транспорта — так её проще тестировать. */
class McpTools(private val engine: Engine) {
    private data class Target(val project: Project, val service: Service?)

    private fun JsonObject.string(name: String): String? = this[name]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    /** Сервис по параметру или по рабочему каталогу (FR-8.2); иначе проект; если проект один — он. */
    private fun target(a: JsonObject, requireProject: Boolean = true): Target? {
        val registry = engine.registry
        val projectArg = a.string("project")
        val project = projectArg?.let { registry.findProject(it) ?: throw McpUserError("Проект «$it» не найден. Доступны: ${projectNames()}") }
        a.string("service")?.let { name ->
            val s = registry.findService(name, project?.id) ?: throw McpUserError("Сервис «$name» не найден")
            return Target(registry.project(s.projectId)!!, s)
        }
        if (project != null) return Target(project, null)
        a.string("cwd")?.let { cwd ->
            registry.resolveService(Path.of(cwd))?.let { return Target(registry.project(it.projectId)!!, it) }
            registry.autoRegister(Path.of(cwd))?.let { return Target(registry.project(it.projectId)!!, it) }
        }
        val all = registry.projects()
        if (all.size == 1) return Target(all.single(), null)
        if (!requireProject) return null
        throw McpUserError(
            if (all.isEmpty()) "В TribeKnows пока нет проектов. Создайте проект в IntelliJ IDEA: окно TribeKnows → База знаний."
            else "Укажите проект (параметр project). Доступны: ${projectNames()}",
        )
    }

    private fun projectNames() = engine.registry.projects().joinToString { "«${it.name}»" }.ifEmpty { "нет проектов" }

    fun listProjects(): String {
        val projects = engine.registry.projects()
        if (projects.isEmpty()) return "Проектов нет. Создайте проект в IntelliJ IDEA: окно TribeKnows → База знаний."
        return projects.joinToString("\n\n") { p ->
            val services = engine.registry.services(p.id)
            val docs = engine.sources.sources(Scope.project(p.id)).count { it.status == SourceStatus.READY }
            buildString {
                append("Проект «${p.name}» (id ${p.id}), общих документов: $docs")
                services.forEach { s ->
                    val n = engine.sources.sources(Scope.service(s.id)).count { it.status == SourceStatus.READY }
                    append("\n  • сервис «${s.name}» (id ${s.id}): ${s.rootPath}, документов: $n")
                }
            }
        }
    }

    fun listServices(a: JsonObject): String {
        val t = target(a)!!
        val services = engine.registry.services(t.project.id)
        if (services.isEmpty()) return "В проекте «${t.project.name}» нет сервисов."
        val list = services.joinToString("\n") { "• «${it.name}» (id ${it.id}, ${it.kind.name.lowercase()}): ${it.rootPath}" }
        val links = engine.links.links(t.project.id).filter { it.status != dev.tribeknows.protocol.LinkStatus.REJECTED }
        if (links.isEmpty()) return list
        return list + "\n\nСвязи:\n" + links.joinToString("\n") {
            "• ${it.label()}" + if (it.status == dev.tribeknows.protocol.LinkStatus.PROPOSED) " — найдена в коде, не подтверждена" else ""
        }
    }

    suspend fun search(a: JsonObject): String = withContext(Dispatchers.IO) {
        val query = a.string("query") ?: throw McpUserError("Параметр query обязателен")
        val t = target(a)!!
        val limit = (a["limit"]?.jsonPrimitive?.intOrNull ?: 8).coerceIn(1, 20)
        val result = engine.search.search(query, engine.search.scopesFor(t.project.id, t.service?.id), limit)
        if (result.hits.isEmpty()) return@withContext "В базе знаний «${t.project.name}» ничего не найдено по запросу «$query»."
        result.hits.withIndex().joinToString("\n\n---\n\n") { (i, h) ->
            "[${i + 1}] ${location(h.link)}\n${h.text.trim()}"
        }
    }

    suspend fun ask(a: JsonObject): String {
        val question = a.string("question") ?: throw McpUserError("Параметр question обязателен")
        val t = target(a)!!
        val events = engine.chat.chat(ChatRequest(listOf(ChatMessage(ChatRole.USER, question)), projectId = t.project.id, serviceId = t.service?.id)).toList()
        events.filterIsInstance<ChatEvent.Error>().firstOrNull()?.let { throw McpUserError(it.message) }
        val answer = events.filterIsInstance<ChatEvent.Delta>().joinToString("") { it.text }.trim()
        val citations = events.filterIsInstance<ChatEvent.Citations>().firstOrNull()?.citations.orEmpty()
        if (citations.isEmpty()) return answer
        return answer + "\n\nИсточники:\n" + citations.joinToString("\n") { "[${it.number}] ${location(it.link)}" }
    }

    fun addDocuments(a: JsonObject): String {
        val paths = (a["paths"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?: a.string("paths")?.let { listOf(it) }
            ?: throw McpUserError("Параметр paths обязателен: список абсолютных путей")
        val t = target(a)!!
        // Без явного сервиса документы идут в общие документы проекта, даже если каталог принадлежит сервису
        val scope = if (a.string("service") != null && t.service != null) Scope.service(t.service.id) else Scope.project(t.project.id)
        val r = engine.ingestion.add(scope, paths)
        return buildString {
            append("В очередь «${engine.ingestion.scopeName(scope)}» поставлено файлов: ${r.queued.size}.")
            if (r.duplicates.isNotEmpty()) append("\nУже загружены (пропущены): ${r.duplicates.joinToString()}")
            r.rejected.forEach { append("\nНе принят ${it.path}: ${it.reason}") }
            if (r.job != null) append("\nСостояние загрузки — инструмент ingestion_status.")
        }
    }

    fun status(a: JsonObject): String {
        val t = target(a, requireProject = false)
        val scopes = t?.let { listOf(Scope.project(it.project.id)) + engine.registry.services(it.project.id).map { s -> Scope.service(s.id) } }
        val jobs = engine.sources.recentJobs(10).filter { scopes == null || it.scope in scopes }
        val failed = (scopes?.let { engine.sources.sourcesOf(it) } ?: engine.sources.sources()).filter { it.status == SourceStatus.FAILED }
        return buildString {
            val active = jobs.filter { it.state == JobState.QUEUED || it.state == JobState.RUNNING }
            if (engine.ingestion.paused.value) append("Очередь на паузе.\n")
            if (active.isEmpty()) append("Активных загрузок нет.")
            active.forEach { append("• ${it.title}: ${it.done + it.failed} из ${it.total}${it.current?.let { c -> ", сейчас: $c" } ?: ""}\n") }
            if (failed.isNotEmpty()) {
                append("\nФайлы с ошибками:")
                failed.take(20).forEach { append("\n• ${it.fileName}: ${it.error}") }
            }
        }.trim()
    }

    private fun requireService(a: JsonObject): Service {
        val t = target(a)!!
        return t.service ?: engine.registry.services(t.project.id).singleOrNull()
            ?: throw McpUserError("Укажите сервис (параметр service). В проекте «${t.project.name}»: " +
                engine.registry.services(t.project.id).joinToString { "«${it.name}»" }.ifEmpty { "сервисов нет" })
    }

    suspend fun guidelines(a: JsonObject): String = withContext(Dispatchers.IO) {
        val service = requireService(a)
        val notes = engine.analyzer.notes(service.id)
        if (notes.isEmpty()) {
            return@withContext "У сервиса «${service.name}» пока нет заметок. Запустите анализ в IntelliJ IDEA: окно TribeKnows → База знаний → «Анализ сервиса»."
        }
        val topic = a.string("topic")
        if (topic == null) {
            return@withContext notes.joinToString("\n\n---\n\n") { n ->
                val body = dev.tribeknows.engine.analysis.NoteFiles.parse(java.nio.file.Files.readString(Path.of(n.path))).body.trim()
                "Файл: ${n.path}\n\n$body"
            }
        }
        val hits = engine.search.search(topic, listOf(dev.tribeknows.engine.search.WeightedScope(Scope.service(service.id), 1.0, service.name)), 30).hits
            .filter { it.link.kind == dev.tribeknows.protocol.SourceKind.NOTE }.take(6)
        if (hits.isEmpty()) return@withContext "В заметках сервиса «${service.name}» нет ничего по теме «$topic». Все заметки — get_guidelines без topic."
        hits.joinToString("\n\n---\n\n") { "${location(it.link)}\n${it.text.trim()}" }
    }

    suspend fun serviceContext(a: JsonObject): String = withContext(Dispatchers.IO) {
        val service = requireService(a)
        val facts = engine.analyzer.facts(service.id)
        val code = engine.code.info(service.id)
        buildString {
            val architecture = dev.tribeknows.engine.analysis.NoteFiles.notePath(Path.of(service.rootPath), dev.tribeknows.protocol.ServiceNotes.ARCHITECTURE)
            if (java.nio.file.Files.isRegularFile(architecture)) {
                append(dev.tribeknows.engine.analysis.NoteFiles.parse(java.nio.file.Files.readString(architecture)).body.trim()).append("\n\n---\n\n")
            }
            append(dev.tribeknows.engine.analysis.FactsCollector.render(facts))
            append("\n## Индекс кода\nФайлов: ${code.files}, фрагментов: ${code.chunks}")
            val notes = engine.analyzer.notes(service.id)
            if (notes.isNotEmpty()) append("\n\n## Заметки\n").append(notes.joinToString("\n") { "- ${it.name}: ${it.path}" })
            else append("\n\nЗаметок нет: анализ сервиса ещё не запускался.")
        }
    }

    suspend fun generate(a: JsonObject, kind: dev.tribeknows.protocol.GenerationKind): String {
        val path = a.string("path")
        val serviceId = if (path == null) requireService(a).id else a.string("service")?.let { requireService(a).id }
        val request = dev.tribeknows.protocol.GenerateRequest(kind, serviceId = serviceId, targetPath = path, method = a.string("method"), instruction = a.string("instruction"))
        val events = engine.codegen.generate(request).toList()
        events.filterIsInstance<dev.tribeknows.protocol.GenerateEvent.Error>().firstOrNull()?.let { throw McpUserError(it.message) }
        val set = events.filterIsInstance<dev.tribeknows.protocol.GenerateEvent.Done>().single().changeSet
        return buildString {
            append("${set.title}. Файлы ниже не записаны на диск — примените их сами.\n")
            set.files.forEach { f ->
                append("\n### ${f.absolutePath} (${when (f.action) { dev.tribeknows.protocol.FileAction.CREATE -> "новый"; dev.tribeknows.protocol.FileAction.MODIFY -> "изменить"; dev.tribeknows.protocol.FileAction.DELETE -> "удалить" }}): ${f.purpose}\n")
                f.problems.forEach { append("Внимание: ").append(it).append('\n') }
                append("```\n").append(f.content.trimEnd()).append("\n```\n")
            }
            if (set.used.isNotEmpty()) append("\nОпиралась на: " + set.used.joinToString { "${it.path} (${it.reason})" })
        }
    }

    fun reindex(a: JsonObject): String {
        a.string("source")?.let { id ->
            val job = engine.ingestion.reindex(id) ?: throw McpUserError("Документ $id не найден")
            return "Документ поставлен на переиндексацию: ${job.title}."
        }
        val service = requireService(a)
        val job = engine.code.reindex(service.id) ?: throw McpUserError("Сервис не найден")
        return "Код сервиса «${service.name}» поставлен на переиндексацию (${job.title}). Состояние — ingestion_status."
    }

    private fun location(link: dev.tribeknows.protocol.SourceLink): String = buildString {
        append(link.label())
        link.serviceName?.let { append(" [сервис $it]") }
        append(" — ").append(link.path)
        link.lineStart?.let { append(":").append(it) }
    }
}
