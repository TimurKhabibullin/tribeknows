package dev.tribeknows.protocol

import kotlinx.serialization.Serializable

object CodePaths {
    /** Пакет изменённых файлов от плагина (FR-4.3). */
    const val FILES_CHANGED = "${ApiPaths.BASE}/files/changed"

    /** `GET` — состояние индекса кода сервиса, `POST …/reindex` — переиндексация. */
    fun code(serviceId: String) = "${KnowledgePaths.SERVICES}/$serviceId/code"
    fun codeReindex(serviceId: String) = "${code(serviceId)}/reindex"
}

/** Тип символа кода (FR-4.1). Определяется по аннотациям, имени и расположению файла. */
@Serializable
enum class SymbolKind {
    CONTROLLER,
    SERVICE,
    REPOSITORY,
    ENTITY,
    DTO,
    MAPPER,
    CONFIGURATION,
    CLIENT,
    LISTENER,
    ERROR_HANDLER,
    EXCEPTION,
    TEST,
    APPLICATION,
    CLASS,
    FUNCTION,
    /** Файлы без грамматики. */
    BUILD,
    CONFIG,
    MIGRATION,
    DOC,
    OTHER,
}

@Serializable
data class FilesChangedRequest(val paths: List<String>)

@Serializable
data class FilesChangedResponse(
    /** Задачи переиндексации по затронутым сервисам. */
    val jobs: List<Job> = emptyList(),
)

/** Состояние индекса кода сервиса. */
@Serializable
data class CodeIndexInfo(
    val serviceId: String,
    val files: Int,
    val chunks: Int,
    /** Файлы, где грамматика нашла ошибки разбора: такие файлы режутся по строкам (docs/adr/0004). */
    val parseErrors: Int,
    val lastIndexedAt: Long? = null,
    val byKind: Map<SymbolKind, Int> = emptyMap(),
)
