package dev.tribeknows.plugin.core

import dev.tribeknows.protocol.AddSourcesRequest
import dev.tribeknows.protocol.AddSourcesResponse
import dev.tribeknows.protocol.AnalysisEstimate
import dev.tribeknows.protocol.AnalysisPaths
import dev.tribeknows.protocol.AnalyzeRequest
import dev.tribeknows.protocol.Job
import dev.tribeknows.protocol.NoteInfo
import dev.tribeknows.protocol.ProjectSettingsRequest
import dev.tribeknows.protocol.ServiceNotes
import dev.tribeknows.protocol.ServiceSettingsRequest
import dev.tribeknows.protocol.ApiPaths
import dev.tribeknows.protocol.ChatHistory
import dev.tribeknows.protocol.ChatSummary
import dev.tribeknows.protocol.GenerateEvent
import dev.tribeknows.protocol.GenerateRequest
import dev.tribeknows.protocol.GenerationPaths
import dev.tribeknows.protocol.CodeIndexInfo
import dev.tribeknows.protocol.CodePaths
import dev.tribeknows.protocol.FilesChangedRequest
import dev.tribeknows.protocol.FilesChangedResponse
import dev.tribeknows.protocol.CoreEvent
import dev.tribeknows.protocol.CreateProjectRequest
import dev.tribeknows.protocol.CreateServiceRequest
import dev.tribeknows.protocol.DiscoverRequest
import dev.tribeknows.protocol.DiscoverResponse
import dev.tribeknows.protocol.IndexInfo
import dev.tribeknows.protocol.KnowledgePaths
import dev.tribeknows.protocol.LinkPaths
import dev.tribeknows.protocol.ServiceLink
import dev.tribeknows.protocol.CreateLinkRequest
import dev.tribeknows.protocol.UpdateLinkRequest
import dev.tribeknows.protocol.MoveSourceRequest
import dev.tribeknows.protocol.Project
import dev.tribeknows.protocol.QueueState
import dev.tribeknows.protocol.RebuildRequest
import dev.tribeknows.protocol.RenameProjectRequest
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.ScopeKind
import dev.tribeknows.protocol.SearchRequest
import dev.tribeknows.protocol.SearchResponse
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.Source
import kotlinx.serialization.builtins.ListSerializer
import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.CoreDescriptor
import dev.tribeknows.protocol.ErrorResponse
import dev.tribeknows.protocol.HealthResponse
import dev.tribeknows.protocol.ProviderTestRequest
import dev.tribeknows.protocol.ProviderTestResponse
import dev.tribeknows.protocol.SecretsRequest
import dev.tribeknows.protocol.Settings
import dev.tribeknows.protocol.TribeJson
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

class CoreApiException(val status: Int, message: String) : IOException(message)

/**
 * Клиент внутреннего API ядра на `java.net.http`: без Ktor и без собственных корутин,
 * которые плагину IDEA подключать нельзя. Все методы блокирующие — вызывать вне EDT.
 */
class CoreClient(val descriptor: CoreDescriptor) {
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .version(HttpClient.Version.HTTP_1_1)
        .build()

    fun health(timeout: Duration = Duration.ofSeconds(3)): HealthResponse =
        TribeJson.decodeFromString(HealthResponse.serializer(), send(get(ApiPaths.HEALTH, timeout)))

    fun presence() {
        send(post(ApiPaths.PRESENCE, null, Duration.ofSeconds(3)))
    }

    fun shutdown() {
        send(post(ApiPaths.SHUTDOWN, null, Duration.ofSeconds(3)))
    }

    fun getSettings(): Settings =
        TribeJson.decodeFromString(Settings.serializer(), send(get(ApiPaths.SETTINGS, DEFAULT_TIMEOUT)))

    fun putSettings(settings: Settings) {
        val body = TribeJson.encodeToString(Settings.serializer(), settings)
        send(request(ApiPaths.SETTINGS, DEFAULT_TIMEOUT).PUT(HttpRequest.BodyPublishers.ofString(body)))
    }

    fun putSecrets(secrets: SecretsRequest) {
        send(post(ApiPaths.SECRETS, TribeJson.encodeToString(SecretsRequest.serializer(), secrets), DEFAULT_TIMEOUT))
    }

    fun testProvider(request: ProviderTestRequest): ProviderTestResponse {
        val body = TribeJson.encodeToString(ProviderTestRequest.serializer(), request)
        return TribeJson.decodeFromString(
            ProviderTestResponse.serializer(),
            send(post(ApiPaths.PROVIDERS_TEST, body, Duration.ofSeconds(45))),
        )
    }

    /**
     * Потоковый ответ. Блокирует поток до конца ответа; прерывание потока обрывает соединение,
     * и ядро отменяет запрос к модели.
     */
    fun chat(request: ChatRequest, onEvent: (ChatEvent) -> Unit) {
        val body = TribeJson.encodeToString(ChatRequest.serializer(), request)
        val httpRequest = request(ApiPaths.CHAT, null)
            .header("Accept", "text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream())
        response.body().use { stream ->
            if (response.statusCode() !in 200..299) {
                throw CoreApiException(response.statusCode(), errorMessage(response.statusCode(), stream.readBytes().decodeToString()))
            }
            SseParser.parse(stream.bufferedReader()) { data ->
                onEvent(TribeJson.decodeFromString(ChatEvent.serializer(), data))
            }
        }
    }

    /** Потоковая генерация кода (FR-7). Блокирует поток до события Done или Error. */
    fun generate(request: GenerateRequest, onEvent: (GenerateEvent) -> Unit) {
        val body = TribeJson.encodeToString(GenerateRequest.serializer(), request)
        val httpRequest = request(GenerationPaths.GENERATE, null)
            .header("Accept", "text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream())
        response.body().use { stream ->
            if (response.statusCode() !in 200..299) {
                throw CoreApiException(response.statusCode(), errorMessage(response.statusCode(), stream.readBytes().decodeToString()))
            }
            SseParser.parse(stream.bufferedReader()) { data -> onEvent(TribeJson.decodeFromString(GenerateEvent.serializer(), data)) }
        }
    }

    // ---------- База знаний ----------

    fun projects(): List<Project> = decode(ListSerializer(Project.serializer()), send(get(KnowledgePaths.PROJECTS, DEFAULT_TIMEOUT)))

    fun createProject(name: String): Project =
        decode(Project.serializer(), send(post(KnowledgePaths.PROJECTS, encode(CreateProjectRequest.serializer(), CreateProjectRequest(name)), DEFAULT_TIMEOUT)))

    fun renameProject(id: String, name: String): Project = decode(Project.serializer(), send(
        request("${KnowledgePaths.PROJECTS}/$id", DEFAULT_TIMEOUT)
            .method("PATCH", HttpRequest.BodyPublishers.ofString(encode(RenameProjectRequest.serializer(), RenameProjectRequest(name)))),
    ))

    fun deleteProject(id: String) { send(request("${KnowledgePaths.PROJECTS}/$id", LONG_TIMEOUT).DELETE()) }

    fun services(projectId: String? = null): List<Service> = decode(
        ListSerializer(Service.serializer()),
        send(get(KnowledgePaths.SERVICES + (projectId?.let { "?projectId=${q(it)}" } ?: ""), DEFAULT_TIMEOUT)),
    )

    fun createService(r: CreateServiceRequest): Service =
        decode(Service.serializer(), send(post(KnowledgePaths.SERVICES, encode(CreateServiceRequest.serializer(), r), DEFAULT_TIMEOUT)))

    fun deleteService(id: String) { send(request("${KnowledgePaths.SERVICES}/$id", LONG_TIMEOUT).DELETE()) }

    fun discover(path: String): DiscoverResponse = decode(
        DiscoverResponse.serializer(),
        send(post(KnowledgePaths.SERVICES_DISCOVER, encode(DiscoverRequest.serializer(), DiscoverRequest(path)), DEFAULT_TIMEOUT)),
    )

    /** Сервис, которому принадлежит путь, или `null`. */
    fun resolveService(path: String): Service? {
        val body = send(get("${KnowledgePaths.SERVICES_RESOLVE}?path=${q(path)}", DEFAULT_TIMEOUT))
        return if (body.isBlank()) null else decode(Service.serializer(), body)
    }

    // ---------- Связи между сервисами (FR-5.1, FR-5.2) ----------

    fun links(projectId: String): List<ServiceLink> =
        decode(ListSerializer(ServiceLink.serializer()), send(get(LinkPaths.project(projectId), DEFAULT_TIMEOUT)))

    fun discoverLinks(projectId: String): List<ServiceLink> =
        decode(ListSerializer(ServiceLink.serializer()), send(post(LinkPaths.discover(projectId), null, LONG_TIMEOUT)))

    fun createLink(r: CreateLinkRequest): ServiceLink =
        decode(ServiceLink.serializer(), send(post(LinkPaths.LINKS, encode(CreateLinkRequest.serializer(), r), DEFAULT_TIMEOUT)))

    fun updateLink(id: String, r: UpdateLinkRequest): ServiceLink = decode(ServiceLink.serializer(), send(
        request(LinkPaths.link(id), DEFAULT_TIMEOUT).method("PATCH", HttpRequest.BodyPublishers.ofString(encode(UpdateLinkRequest.serializer(), r))),
    ))

    fun deleteLink(id: String) { send(request(LinkPaths.link(id), DEFAULT_TIMEOUT).DELETE()) }

    fun sources(scope: Scope? = null): List<Source> {
        val query = when (scope?.kind) {
            ScopeKind.PROJECT -> "?projectId=${q(scope.id)}"
            ScopeKind.SERVICE -> "?serviceId=${q(scope.id)}"
            null -> ""
        }
        return decode(ListSerializer(Source.serializer()), send(get(KnowledgePaths.SOURCES + query, DEFAULT_TIMEOUT)))
    }

    fun addSources(scope: Scope, paths: List<String>): AddSourcesResponse = decode(
        AddSourcesResponse.serializer(),
        send(post(KnowledgePaths.SOURCES, encode(AddSourcesRequest.serializer(), AddSourcesRequest(scope, paths)), LONG_TIMEOUT)),
    )

    fun deleteSource(id: String) { send(request("${KnowledgePaths.SOURCES}/$id", DEFAULT_TIMEOUT).DELETE()) }

    fun reindexSource(id: String) { send(post("${KnowledgePaths.SOURCES}/$id/reindex", null, DEFAULT_TIMEOUT)) }

    fun moveSource(id: String, scope: Scope) {
        send(post("${KnowledgePaths.SOURCES}/$id/move", encode(MoveSourceRequest.serializer(), MoveSourceRequest(scope)), LONG_TIMEOUT))
    }

    fun queue(): QueueState = decode(QueueState.serializer(), send(get(KnowledgePaths.JOBS, DEFAULT_TIMEOUT)))

    fun cancelJob(id: String) { send(post("${KnowledgePaths.JOBS}/$id/cancel", null, DEFAULT_TIMEOUT)) }

    fun pauseQueue(pause: Boolean) { send(post(if (pause) KnowledgePaths.QUEUE_PAUSE else KnowledgePaths.QUEUE_RESUME, null, DEFAULT_TIMEOUT)) }

    fun indexes(): List<IndexInfo> = decode(ListSerializer(IndexInfo.serializer()), send(get(KnowledgePaths.INDEXES, LONG_TIMEOUT)))

    fun rebuildIndexes() { send(post(KnowledgePaths.INDEXES_REBUILD, encode(RebuildRequest.serializer(), RebuildRequest()), LONG_TIMEOUT)) }

    fun filesChanged(paths: List<String>): FilesChangedResponse = decode(
        FilesChangedResponse.serializer(),
        send(post(CodePaths.FILES_CHANGED, encode(FilesChangedRequest.serializer(), FilesChangedRequest(paths)), DEFAULT_TIMEOUT)),
    )

    fun codeInfo(serviceId: String): CodeIndexInfo = decode(CodeIndexInfo.serializer(), send(get(CodePaths.code(serviceId), DEFAULT_TIMEOUT)))

    fun reindexCode(serviceId: String) { send(post(CodePaths.codeReindex(serviceId), null, LONG_TIMEOUT)) }

    fun estimateAnalysis(serviceId: String, notes: List<String> = ServiceNotes.ALL): AnalysisEstimate = decode(
        AnalysisEstimate.serializer(),
        send(post(AnalysisPaths.estimate(serviceId), encode(AnalyzeRequest.serializer(), AnalyzeRequest(notes)), LONG_TIMEOUT)),
    )

    fun analyze(serviceId: String, notes: List<String>): Job = decode(
        Job.serializer(),
        send(post(AnalysisPaths.analyze(serviceId), encode(AnalyzeRequest.serializer(), AnalyzeRequest(notes)), LONG_TIMEOUT)),
    )

    fun notes(serviceId: String): List<NoteInfo> = decode(ListSerializer(NoteInfo.serializer()), send(get(AnalysisPaths.notes(serviceId), DEFAULT_TIMEOUT)))

    fun acceptNote(serviceId: String, name: String) { send(post(AnalysisPaths.noteAccept(serviceId, name), null, DEFAULT_TIMEOUT)) }

    fun rejectNote(serviceId: String, name: String) { send(post(AnalysisPaths.noteReject(serviceId, name), null, DEFAULT_TIMEOUT)) }

    fun setKeepNotesInGit(serviceId: String, keep: Boolean): Service = decode(
        Service.serializer(),
        send(request(AnalysisPaths.serviceSettings(serviceId), DEFAULT_TIMEOUT).PUT(
            HttpRequest.BodyPublishers.ofString(encode(ServiceSettingsRequest.serializer(), ServiceSettingsRequest(keep))),
        )),
    )

    fun setLocalOnly(projectId: String, localOnly: Boolean): Project = decode(
        Project.serializer(),
        send(request(AnalysisPaths.projectSettings(projectId), DEFAULT_TIMEOUT).PUT(
            HttpRequest.BodyPublishers.ofString(encode(ProjectSettingsRequest.serializer(), ProjectSettingsRequest(localOnly))),
        )),
    )

    fun search(r: SearchRequest): SearchResponse =
        decode(SearchResponse.serializer(), send(post(KnowledgePaths.SEARCH, encode(SearchRequest.serializer(), r), LONG_TIMEOUT)))

    fun chats(projectId: String?): List<ChatSummary> = decode(
        ListSerializer(ChatSummary.serializer()),
        send(get(KnowledgePaths.CHATS + (projectId?.let { "?projectId=${q(it)}" } ?: ""), DEFAULT_TIMEOUT)),
    )

    fun chatHistory(id: String): ChatHistory = decode(ChatHistory.serializer(), send(get("${KnowledgePaths.CHATS}/$id", DEFAULT_TIMEOUT)))

    fun deleteChat(id: String) { send(request("${KnowledgePaths.CHATS}/$id", DEFAULT_TIMEOUT).DELETE()) }

    /**
     * Поток событий ядра. Блокирует поток до разрыва соединения; прерывание потока закрывает соединение.
     */
    fun events(onEvent: (CoreEvent) -> Unit) {
        val httpRequest = request(KnowledgePaths.EVENTS, null).header("Accept", "text/event-stream").GET().build()
        val response = http.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream())
        response.body().use { stream ->
            if (response.statusCode() !in 200..299) throw CoreApiException(response.statusCode(), "HTTP ${response.statusCode()}")
            SseParser.parse(stream.bufferedReader()) { data ->
                runCatching { TribeJson.decodeFromString(CoreEvent.serializer(), data) }.onSuccess(onEvent)
            }
        }
    }

    private fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, body: String): T = TribeJson.decodeFromString(serializer, body)
    private fun <T> encode(serializer: kotlinx.serialization.KSerializer<T>, value: T): String = TribeJson.encodeToString(serializer, value)
    private fun q(value: String): String = java.net.URLEncoder.encode(value, Charsets.UTF_8)

    private fun request(path: String, timeout: Duration?): HttpRequest.Builder =
        HttpRequest.newBuilder(URI("http://127.0.0.1:${descriptor.port}$path"))
            .header("Authorization", "Bearer ${descriptor.token}")
            .header("Content-Type", "application/json")
            .apply { if (timeout != null) timeout(timeout) }

    private fun get(path: String, timeout: Duration) = request(path, timeout).GET()

    private fun post(path: String, body: String?, timeout: Duration) = request(path, timeout)
        .POST(if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))

    private fun send(builder: HttpRequest.Builder): String {
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() !in 200..299) {
            throw CoreApiException(response.statusCode(), errorMessage(response.statusCode(), response.body()))
        }
        return response.body()
    }

    private fun errorMessage(status: Int, body: String): String =
        runCatching { TribeJson.decodeFromString(ErrorResponse.serializer(), body).error }.getOrNull()
            ?: "HTTP $status"

    companion object {
        private val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(10)
        private val LONG_TIMEOUT: Duration = Duration.ofSeconds(60)
    }
}
