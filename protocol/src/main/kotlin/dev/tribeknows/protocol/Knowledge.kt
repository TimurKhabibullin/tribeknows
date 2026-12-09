package dev.tribeknows.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

object KnowledgePaths {
    const val PROJECTS = "${ApiPaths.BASE}/projects"
    const val SERVICES = "${ApiPaths.BASE}/services"
    const val SERVICES_DISCOVER = "${ApiPaths.BASE}/services/discover"
    const val SERVICES_RESOLVE = "${ApiPaths.BASE}/services/resolve"
    const val SOURCES = "${ApiPaths.BASE}/sources"
    const val JOBS = "${ApiPaths.BASE}/jobs"
    const val QUEUE_PAUSE = "${ApiPaths.BASE}/queue/pause"
    const val QUEUE_RESUME = "${ApiPaths.BASE}/queue/resume"
    const val EVENTS = "${ApiPaths.BASE}/events"
    const val SEARCH = "${ApiPaths.BASE}/search"
    const val CHATS = "${ApiPaths.BASE}/chats"
    const val USAGE = "${ApiPaths.BASE}/usage"
    const val INDEXES = "${ApiPaths.BASE}/indexes"
    const val INDEXES_REBUILD = "${ApiPaths.BASE}/indexes/rebuild"
    const val MCP = "/mcp"
}

// ---------- Реестр ----------

@Serializable
data class Project(
    val id: String,
    val name: String,
    val createdAt: Long,
    /** Режим «только локальные модели» (FR-9.5): облачные вызовы для проекта запрещены. */
    val localOnly: Boolean = false,
)

@Serializable
enum class ServiceKind { REPOSITORY, MODULE }

@Serializable
data class Service(
    val id: String,
    val projectId: String,
    val name: String,
    val rootPath: String,
    val kind: ServiceKind,
    val createdAt: Long,
    /** «Хранить заметки в git» (FR-3.8): `.tribe/` не добавляется в `.git/info/exclude`. */
    val keepNotesInGit: Boolean = false,
)

@Serializable
data class CreateProjectRequest(val name: String)

@Serializable
data class RenameProjectRequest(val name: String)

@Serializable
data class CreateServiceRequest(
    val projectId: String,
    val name: String,
    val rootPath: String,
    val kind: ServiceKind = ServiceKind.REPOSITORY,
    /** Записать `.tribe/service.yaml`, чтобы сервис подхватывался автоматически (FR-1.2). */
    val writeServiceYaml: Boolean = true,
)

@Serializable
data class DiscoverRequest(val path: String)

/** Что найдено в папке: описание сервиса из `.tribe/service.yaml` и модули сборки. */
@Serializable
data class DiscoverResponse(
    val rootPath: String,
    val suggestedName: String,
    val serviceYaml: ServiceYaml? = null,
    /** Сервис уже зарегистрирован в реестре. */
    val registered: Service? = null,
    val modules: List<ModuleCandidate> = emptyList(),
)

@Serializable
data class ServiceYaml(
    val name: String,
    val project: String,
    val id: String? = null,
    val keepNotesInGit: Boolean = false,
    /** Подтверждённые связи с другими сервисами проекта (FR-5.2). */
    val links: List<YamlLink> = emptyList(),
)

@Serializable
data class ModuleCandidate(
    val name: String,
    val path: String,
    val registered: Service? = null,
)

// ---------- Области поиска ----------

@Serializable
enum class ScopeKind { PROJECT, SERVICE }

/** Область базы знаний: проект целиком (общие документы) или отдельный сервис. */
@Serializable
data class Scope(val kind: ScopeKind, val id: String) {
    override fun toString(): String = "${kind.name.lowercase()}:$id"

    companion object {
        fun project(id: String) = Scope(ScopeKind.PROJECT, id)
        fun service(id: String) = Scope(ScopeKind.SERVICE, id)
    }
}

// ---------- Источники ----------

@Serializable
enum class SourceStatus { QUEUED, INDEXING, READY, FAILED }

@Serializable
enum class SourceFormat { PDF, DOCX, DOC, HTML, MHTML, WEBARCHIVE, MARKDOWN, TEXT, UNKNOWN }

@Serializable
data class Source(
    val id: String,
    val scope: Scope,
    val fileName: String,
    val format: SourceFormat,
    /** Откуда файл загружен. */
    val originalPath: String,
    /** Копия, с которой работает ядро; ссылки в ответах ведут на неё. */
    val storedPath: String,
    val sha256: String,
    val sizeBytes: Long,
    val status: SourceStatus,
    val error: String? = null,
    val chunkCount: Int = 0,
    val jobId: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
data class AddSourcesRequest(val scope: Scope, val paths: List<String>)

@Serializable
data class AddSourcesResponse(
    val job: Job?,
    val queued: List<Source>,
    /** Файлы, которые уже есть в этой области с тем же содержимым. */
    val duplicates: List<String> = emptyList(),
    val rejected: List<RejectedFile> = emptyList(),
)

@Serializable
data class RejectedFile(val path: String, val reason: String)

@Serializable
data class MoveSourceRequest(val scope: Scope)

// ---------- Фоновые задачи ----------

@Serializable
enum class JobType { INGEST, REINDEX, CODE_INDEX, ANALYZE }

@Serializable
enum class JobState { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

@Serializable
data class Job(
    val id: String,
    val type: JobType,
    val scope: Scope?,
    val title: String,
    val state: JobState,
    val total: Int,
    val done: Int,
    val failed: Int,
    val current: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
data class QueueState(val paused: Boolean, val jobs: List<Job>)

/** События ядра для плагина. Поток `GET /events`, каждое событие — строка `data:` с JSON. */
@Serializable
sealed interface CoreEvent {
    @Serializable
    @SerialName("job")
    data class JobChanged(val job: Job) : CoreEvent

    @Serializable
    @SerialName("source")
    data class SourceChanged(val source: Source) : CoreEvent

    @Serializable
    @SerialName("source_deleted")
    data class SourceDeleted(val id: String, val scope: Scope) : CoreEvent

    @Serializable
    @SerialName("registry")
    data object RegistryChanged : CoreEvent

    @Serializable
    @SerialName("queue")
    data class QueueChanged(val paused: Boolean) : CoreEvent

    @Serializable
    @SerialName("code_index")
    data class CodeIndexChanged(val info: CodeIndexInfo) : CoreEvent

    @Serializable
    @SerialName("analysis")
    data class AnalysisFinished(val result: AnalysisResult) : CoreEvent

    @Serializable
    @SerialName("model_download")
    data class ModelDownload(val model: String, val doneBytes: Long, val totalBytes: Long, val finished: Boolean) : CoreEvent

    @Serializable
    @SerialName("links")
    data class LinksChanged(val projectId: String) : CoreEvent
}

// ---------- Индексы ----------

@Serializable
data class IndexInfo(
    val scope: Scope,
    val embeddingModel: String?,
    val dimension: Int?,
    val chunkCount: Int,
    /** Индекс построен другой моделью эмбеддингов и требует пересборки (FR-4.4). */
    val needsRebuild: Boolean,
)

@Serializable
data class RebuildRequest(val scopes: List<Scope> = emptyList())

// ---------- Поиск и ссылки ----------

@Serializable
enum class SourceKind { DOCUMENT, NOTE, CODE }

/** Место в источнике, куда ведёт ссылка из ответа. */
@Serializable
data class SourceLink(
    val kind: SourceKind,
    val sourceId: String,
    /** Файл, который открывает плагин. */
    val path: String,
    val title: String,
    val headingPath: List<String> = emptyList(),
    val page: Int? = null,
    val lineStart: Int? = null,
    val lineEnd: Int? = null,
    /** Сервис, из которого пришёл фрагмент (для результатов из других областей). */
    val serviceName: String? = null,
    /** Для кода: символ, например `OrderService.create`. */
    val symbol: String? = null,
    val symbolKind: SymbolKind? = null,
) {
    /** Короткая подпись: «guide.pdf, стр. 4», «README.md › Установка» или «src/…/OrderService.kt:42 (OrderService.create)». */
    fun label(): String = buildString {
        if (kind == SourceKind.CODE) {
            append(title)
            if (lineStart != null) append(":").append(lineStart)
            if (symbol != null) append(" (").append(symbol).append(")")
            return@buildString
        }
        append(title)
        if (page != null) append(", стр. ").append(page)
        if (headingPath.isNotEmpty()) append(" › ").append(headingPath.last())
        if (page == null && headingPath.isEmpty() && lineStart != null) append(":").append(lineStart)
    }
}

@Serializable
data class SearchRequest(
    val query: String,
    val projectId: String? = null,
    val serviceId: String? = null,
    /** Явный список областей вместо вычисленного по проекту и сервису (FR-5.4). */
    val scopes: List<Scope> = emptyList(),
    val limit: Int = 10,
    /** Только сам сервис и общие документы проекта, без связанных сервисов (FR-5.4). */
    val serviceOnly: Boolean = false,
)

@Serializable
data class SearchHit(
    val chunkId: String,
    val scope: Scope,
    val link: SourceLink,
    val text: String,
    val score: Double,
    val vectorRank: Int? = null,
    val textRank: Int? = null,
    /** Доля значимых слов запроса, найденных во фрагменте. */
    val termCoverage: Double? = null,
)

@Serializable
data class SearchResponse(val hits: List<SearchHit>)

/** Номер источника в ответе модели и куда он ведёт. */
@Serializable
data class Citation(val number: Int, val link: SourceLink)

// ---------- История диалогов и расход токенов ----------

@Serializable
data class ChatSummary(
    val id: String,
    val projectId: String?,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
data class StoredMessage(
    val role: ChatRole,
    val text: String,
    val citations: List<Citation> = emptyList(),
    val createdAt: Long,
)

@Serializable
data class ChatHistory(val chat: ChatSummary, val messages: List<StoredMessage>)

@Serializable
data class UsageRow(
    val projectId: String?,
    val role: ModelRole,
    val model: String,
    val inputTokens: Long,
    val outputTokens: Long,
    val requests: Long,
)

@Serializable
data class UsageResponse(val rows: List<UsageRow>)
