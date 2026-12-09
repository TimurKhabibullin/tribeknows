package dev.tribeknows.server

import dev.tribeknows.engine.Engine
import dev.tribeknows.protocol.AddSourcesRequest
import dev.tribeknows.protocol.AnalyzeRequest
import dev.tribeknows.protocol.ProjectSettingsRequest
import dev.tribeknows.protocol.ServiceSettingsRequest
import dev.tribeknows.protocol.CodePaths
import dev.tribeknows.protocol.CoreEvent
import dev.tribeknows.protocol.FilesChangedRequest
import dev.tribeknows.protocol.FilesChangedResponse
import dev.tribeknows.protocol.CreateProjectRequest
import dev.tribeknows.protocol.CreateServiceRequest
import dev.tribeknows.protocol.DiscoverRequest
import dev.tribeknows.protocol.ErrorResponse
import dev.tribeknows.protocol.KnowledgePaths
import dev.tribeknows.protocol.LinkPaths
import dev.tribeknows.protocol.CreateLinkRequest
import dev.tribeknows.protocol.UpdateLinkRequest
import dev.tribeknows.protocol.MoveSourceRequest
import dev.tribeknows.protocol.QueueState
import dev.tribeknows.protocol.RebuildRequest
import dev.tribeknows.protocol.RenameProjectRequest
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.ScopeKind
import dev.tribeknows.protocol.SearchRequest
import dev.tribeknows.protocol.SearchResponse
import dev.tribeknows.protocol.SourceStatus
import dev.tribeknows.protocol.TribeJson
import dev.tribeknows.protocol.UsageResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.request.receiveNullable
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.nio.file.Path

private suspend fun ApplicationCall.notFound(what: String) = respond(HttpStatusCode.NotFound, ErrorResponse("$what не найден"))

private fun ApplicationCall.scopeParam(): Scope? {
    val p = request.queryParameters
    return p["serviceId"]?.let { Scope.service(it) } ?: p["projectId"]?.let { Scope.project(it) }
}

/** Маршруты базы знаний: реестр, источники, задачи, события, поиск, история. */
fun Route.knowledgeRoutes(engine: Engine) {
    // ---------- Реестр ----------
    get(KnowledgePaths.PROJECTS) { call.respond(engine.registry.projects()) }
    post(KnowledgePaths.PROJECTS) { call.respond(engine.registry.createProject(call.receive<CreateProjectRequest>().name)) }
    patch("${KnowledgePaths.PROJECTS}/{id}") {
        call.respond(engine.registry.renameProject(call.parameters["id"]!!, call.receive<RenameProjectRequest>().name))
    }
    delete("${KnowledgePaths.PROJECTS}/{id}") {
        val removed = withContext(Dispatchers.IO) { engine.deleteProject(call.parameters["id"]!!) }
        if (removed == null) call.notFound("Проект") else call.respond(HttpStatusCode.NoContent)
    }
    get("${KnowledgePaths.PROJECTS}/{id}/services") { call.respond(engine.registry.services(call.parameters["id"]!!)) }

    get(KnowledgePaths.SERVICES) { call.respond(engine.registry.services(call.request.queryParameters["projectId"])) }
    post(KnowledgePaths.SERVICES) {
        val r = call.receive<CreateServiceRequest>()
        call.respond(engine.registry.createService(r.projectId, r.name, r.rootPath, r.kind, r.writeServiceYaml))
    }
    delete("${KnowledgePaths.SERVICES}/{id}") {
        val removed = withContext(Dispatchers.IO) { engine.deleteService(call.parameters["id"]!!) }
        if (removed == null) call.notFound("Сервис") else call.respond(HttpStatusCode.NoContent)
    }
    post(KnowledgePaths.SERVICES_DISCOVER) {
        val path = Path.of(call.receive<DiscoverRequest>().path)
        // Сервис с .tribe/service.yaml подхватывается сразу (FR-1.2)
        engine.registry.autoRegister(path)
        call.respond(engine.registry.discover(path))
    }
    get(KnowledgePaths.SERVICES_RESOLVE) {
        val path = call.request.queryParameters["path"] ?: return@get call.respond(HttpStatusCode.BadRequest, ErrorResponse("Нужен параметр path"))
        val service = engine.registry.resolveService(Path.of(path))
        if (service == null) call.respond(HttpStatusCode.NoContent) else call.respond(service)
    }

    // ---------- Источники ----------
    get(KnowledgePaths.SOURCES) {
        val status = call.request.queryParameters["status"]?.let { SourceStatus.valueOf(it) }
        call.respond(engine.sources.sources(call.scopeParam(), status))
    }
    post(KnowledgePaths.SOURCES) {
        val r = call.receive<AddSourcesRequest>()
        call.respond(withContext(Dispatchers.IO) { engine.ingestion.add(r.scope, r.paths) })
    }
    delete("${KnowledgePaths.SOURCES}/{id}") {
        if (engine.ingestion.delete(call.parameters["id"]!!) == null) call.notFound("Документ") else call.respond(HttpStatusCode.NoContent)
    }
    post("${KnowledgePaths.SOURCES}/{id}/reindex") {
        val job = engine.ingestion.reindex(call.parameters["id"]!!)
        if (job == null) call.notFound("Документ") else call.respond(job)
    }
    post("${KnowledgePaths.SOURCES}/{id}/move") {
        val moved = withContext(Dispatchers.IO) { engine.ingestion.move(call.parameters["id"]!!, call.receive<MoveSourceRequest>().scope) }
        if (moved == null) call.notFound("Документ") else call.respond(moved)
    }

    // ---------- Задачи и события ----------
    get(KnowledgePaths.JOBS) { call.respond(QueueState(engine.ingestion.paused.value, engine.sources.recentJobs())) }
    post("${KnowledgePaths.JOBS}/{id}/cancel") {
        val job = engine.ingestion.cancel(call.parameters["id"]!!)
        if (job == null) call.notFound("Задача") else call.respond(job)
    }
    post(KnowledgePaths.QUEUE_PAUSE) { engine.ingestion.pause(); call.respond(HttpStatusCode.NoContent) }
    post(KnowledgePaths.QUEUE_RESUME) { engine.ingestion.resume(); call.respond(HttpStatusCode.NoContent) }

    get(KnowledgePaths.EVENTS) {
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
            coroutineScope {
                // Комментарий раз в 15 секунд: клиент видит, что соединение живо
                val ping = launch {
                    while (true) {
                        delay(15_000)
                        writeStringUtf8(": ping\n\n")
                        flush()
                    }
                }
                try {
                    writeStringUtf8(": connected\n\n")
                    flush()
                    engine.events.events.collect { event ->
                        writeStringUtf8("data: ${TribeJson.encodeToString(CoreEvent.serializer(), event)}\n\n")
                        flush()
                    }
                } finally {
                    ping.cancel()
                }
            }
        }
    }

    // ---------- Индексы ----------
    get(KnowledgePaths.INDEXES) { call.respond(withContext(Dispatchers.IO) { engine.indexInfo() }) }
    post(KnowledgePaths.INDEXES_REBUILD) {
        val requested = call.receive<RebuildRequest>().scopes
        val scopes = requested.ifEmpty { engine.indexInfo().filter { it.needsRebuild }.map { it.scope } }
        call.respond(withContext(Dispatchers.IO) { engine.rebuild(scopes) })
    }

    // ---------- Анализ сервиса и заметки ----------
    get("${KnowledgePaths.SERVICES}/{id}/facts") {
        call.respond(withContext(Dispatchers.IO) { engine.analyzer.facts(call.parameters["id"]!!) })
    }
    post("${KnowledgePaths.SERVICES}/{id}/analyze/estimate") {
        val r = call.receiveNullable<AnalyzeRequest>() ?: AnalyzeRequest()
        call.respond(withContext(Dispatchers.IO) { engine.analyzer.estimate(call.parameters["id"]!!, r.notes) })
    }
    post("${KnowledgePaths.SERVICES}/{id}/analyze") {
        val r = call.receiveNullable<AnalyzeRequest>() ?: AnalyzeRequest()
        call.respond(withContext(Dispatchers.IO) { engine.analyzer.start(call.parameters["id"]!!, r.notes) })
    }
    get("${KnowledgePaths.SERVICES}/{id}/notes") {
        call.respond(withContext(Dispatchers.IO) { engine.analyzer.notes(call.parameters["id"]!!) })
    }
    post("${KnowledgePaths.SERVICES}/{id}/notes/{name}/accept") {
        val note = withContext(Dispatchers.IO) { engine.analyzer.accept(call.parameters["id"]!!, call.parameters["name"]!!) }
        if (note == null) call.notFound("Предложенная версия заметки") else call.respond(note)
    }
    post("${KnowledgePaths.SERVICES}/{id}/notes/{name}/reject") {
        withContext(Dispatchers.IO) { engine.analyzer.reject(call.parameters["id"]!!, call.parameters["name"]!!) }
        call.respond(HttpStatusCode.NoContent)
    }
    put("${KnowledgePaths.SERVICES}/{id}/settings") {
        val r = call.receive<ServiceSettingsRequest>()
        call.respond(withContext(Dispatchers.IO) { engine.registry.setKeepNotesInGit(call.parameters["id"]!!, r.keepNotesInGit) })
    }
    put("${KnowledgePaths.PROJECTS}/{id}/settings") {
        val r = call.receive<ProjectSettingsRequest>()
        call.respond(withContext(Dispatchers.IO) { engine.registry.setLocalOnly(call.parameters["id"]!!, r.localOnly) })
    }

    // ---------- Связи между сервисами ----------
    get("${KnowledgePaths.PROJECTS}/{id}/links") {
        val id = call.parameters["id"]!!
        if (engine.registry.project(id) == null) call.notFound("Проект") else call.respond(withContext(Dispatchers.IO) { engine.links.links(id) })
    }
    post("${KnowledgePaths.PROJECTS}/{id}/links/discover") {
        call.respond(withContext(Dispatchers.IO) { engine.links.discover(call.parameters["id"]!!) })
    }
    post(LinkPaths.LINKS) { call.respond(withContext(Dispatchers.IO) { engine.links.create(call.receive<CreateLinkRequest>()) }) }
    patch("${LinkPaths.LINKS}/{id}") {
        val r = call.receive<UpdateLinkRequest>()
        val link = withContext(Dispatchers.IO) { engine.links.update(call.parameters["id"]!!, r) }
        if (link == null) call.notFound("Связь") else call.respond(link)
    }
    delete("${LinkPaths.LINKS}/{id}") {
        val removed = withContext(Dispatchers.IO) { engine.links.delete(call.parameters["id"]!!) }
        if (removed == null) call.notFound("Связь") else call.respond(HttpStatusCode.NoContent)
    }

    // ---------- Код ----------
    post(CodePaths.FILES_CHANGED) {
        val r = call.receive<FilesChangedRequest>()
        call.respond(FilesChangedResponse(withContext(Dispatchers.IO) { engine.code.filesChanged(r.paths) }))
    }
    get("${KnowledgePaths.SERVICES}/{id}/code") {
        val id = call.parameters["id"]!!
        if (engine.registry.service(id) == null) call.notFound("Сервис") else call.respond(engine.code.info(id))
    }
    post("${KnowledgePaths.SERVICES}/{id}/code/reindex") {
        val job = withContext(Dispatchers.IO) { engine.code.reindex(call.parameters["id"]!!) }
        if (job == null) call.notFound("Сервис") else call.respond(job)
    }

    // ---------- Поиск и история ----------
    post(KnowledgePaths.SEARCH) {
        val r = call.receive<SearchRequest>()
        val result = withContext(Dispatchers.IO) {
            engine.search.search(r.query, engine.search.scopesFor(r.projectId, r.serviceId, r.scopes, r.serviceOnly), r.limit.coerceIn(1, 50))
        }
        call.respond(SearchResponse(result.hits))
    }
    get(KnowledgePaths.CHATS) { call.respond(engine.history.chats(call.request.queryParameters["projectId"])) }
    get("${KnowledgePaths.CHATS}/{id}") {
        val h = engine.history.history(call.parameters["id"]!!)
        if (h == null) call.notFound("Диалог") else call.respond(h)
    }
    delete("${KnowledgePaths.CHATS}/{id}") { engine.history.deleteChat(call.parameters["id"]!!); call.respond(HttpStatusCode.NoContent) }
    get(KnowledgePaths.USAGE) { call.respond(UsageResponse(engine.history.usage(call.request.queryParameters["projectId"]))) }
}

internal fun scopeOf(kind: String, id: String) = Scope(ScopeKind.valueOf(kind.uppercase()), id)
