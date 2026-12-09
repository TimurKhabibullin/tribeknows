package dev.tribeknows.protocol

import kotlinx.serialization.Serializable

/** Связи между сервисами проекта (FR-5.1, FR-5.2). */
object LinkPaths {
    const val LINKS = "${ApiPaths.BASE}/links"
    fun project(projectId: String) = "${KnowledgePaths.PROJECTS}/$projectId/links"
    fun discover(projectId: String) = "${project(projectId)}/discover"
    fun link(id: String) = "$LINKS/$id"
}

@Serializable
enum class LinkKind {
    /** HTTP-клиент: Feign, WebClient, RestClient, адрес `http://имя-сервиса` или `lb://имя-сервиса`. */
    HTTP,
    KAFKA,
    RABBIT,
    GRPC,
    OPENAPI,
    /** Общая библиотека проекта: зависимость сборки на артефакт другого сервиса. */
    LIBRARY,
    OTHER;

    fun title() = when (this) {
        HTTP -> "HTTP"
        KAFKA -> "Kafka"
        RABBIT -> "RabbitMQ"
        GRPC -> "gRPC"
        OPENAPI -> "OpenAPI"
        LIBRARY -> "библиотека"
        OTHER -> "другое"
    }
}

@Serializable
enum class LinkStatus { PROPOSED, CONFIRMED, REJECTED }

/** Место в коде или конфигурации, по которому найдена связь. */
@Serializable
data class LinkEvidence(
    val serviceId: String,
    /** Путь от корня сервиса. */
    val path: String,
    val line: Int,
    val text: String,
)

/**
 * Связь «[fromServiceId] использует [toServiceId]»: вызывает по HTTP или gRPC, отправляет сообщения
 * в очередь или топик, который читает [toServiceId], зависит от его библиотеки.
 */
@Serializable
data class ServiceLink(
    val id: String,
    val projectId: String,
    val fromServiceId: String,
    val fromName: String,
    val toServiceId: String,
    val toName: String,
    val kind: LinkKind,
    /** Что связывает: имя сервиса в адресе, топик, очередь, gRPC-сервис, артефакт. */
    val detail: String,
    val status: LinkStatus,
    /** Добавлена пользователем, а не найдена в коде. */
    val manual: Boolean = false,
    val evidence: List<LinkEvidence> = emptyList(),
    val updatedAt: Long,
) {
    fun label() = "$fromName → $toName (${kind.title()}: $detail)"
}

@Serializable
data class CreateLinkRequest(
    val fromServiceId: String,
    val toServiceId: String,
    val kind: LinkKind = LinkKind.OTHER,
    val detail: String = "",
)

@Serializable
data class UpdateLinkRequest(
    val status: LinkStatus? = null,
    val kind: LinkKind? = null,
    val detail: String? = null,
)

/** Связь в `.tribe/service.yaml` сервиса-источника: подтверждённые связи переживают переустановку. */
@Serializable
data class YamlLink(
    /** Имя сервиса-цели в проекте. */
    val service: String,
    val kind: LinkKind = LinkKind.OTHER,
    val detail: String = "",
)
