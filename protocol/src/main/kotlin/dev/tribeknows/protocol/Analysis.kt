package dev.tribeknows.protocol

import kotlinx.serialization.Serializable

object AnalysisPaths {
    fun estimate(serviceId: String) = "${KnowledgePaths.SERVICES}/$serviceId/analyze/estimate"
    fun analyze(serviceId: String) = "${KnowledgePaths.SERVICES}/$serviceId/analyze"
    fun facts(serviceId: String) = "${KnowledgePaths.SERVICES}/$serviceId/facts"
    fun notes(serviceId: String) = "${KnowledgePaths.SERVICES}/$serviceId/notes"
    fun noteAccept(serviceId: String, name: String) = "${notes(serviceId)}/$name/accept"
    fun noteReject(serviceId: String, name: String) = "${notes(serviceId)}/$name/reject"
    fun serviceSettings(serviceId: String) = "${KnowledgePaths.SERVICES}/$serviceId/settings"
    fun projectSettings(projectId: String) = "${KnowledgePaths.PROJECTS}/$projectId/settings"
}

/** Заметки сервиса из FR-3.2 — имена файлов в `.tribe/` без расширения. */
object ServiceNotes {
    const val ARCHITECTURE = "architecture"
    const val GUIDELINES = "guidelines"
    const val CODE_STYLE = "code-style"
    const val LIBRARIES = "libraries"
    const val DOMAIN_MODEL = "domain-model"
    const val TESTING = "testing"
    const val INTEGRATIONS = "integrations"

    val ALL = listOf(ARCHITECTURE, GUIDELINES, CODE_STYLE, LIBRARIES, DOMAIN_MODEL, TESTING, INTEGRATIONS)

    fun title(name: String) = when (name) {
        ARCHITECTURE -> "Архитектура"
        GUIDELINES -> "Принятые подходы"
        CODE_STYLE -> "Стиль кода"
        LIBRARIES -> "Библиотеки"
        DOMAIN_MODEL -> "Доменная модель"
        TESTING -> "Тестирование"
        INTEGRATIONS -> "Интеграции"
        else -> name
    }
}

/** Оценка объёма анализа перед запуском (FR-3.7). */
@Serializable
data class AnalysisEstimate(
    val serviceId: String,
    val files: Int,
    val lines: Int,
    val packages: Int,
    /** Число запросов к модели: сводки по частям сервиса и по одному на заметку. */
    val llmCalls: Int,
    val inputTokens: Int,
    val outputTokens: Int,
    /** `provider:model` модели анализа или `null`, если она не настроена. */
    val model: String?,
    /** Код сервиса уйдёт облачному провайдеру (FR-9.5). */
    val cloud: Boolean,
    /** Заметки с ручными правками: их новые версии будут предложены как diff (FR-3.5). */
    val editedNotes: List<String> = emptyList(),
    /** Почему запуск невозможен: модель не выбрана, проект только для локальных моделей и т. п. */
    val blockedReason: String? = null,
)

@Serializable
data class AnalyzeRequest(val notes: List<String> = ServiceNotes.ALL)

@Serializable
enum class NoteStatus {
    /** Файл совпадает с тем, что сгенерировал анализ. */
    GENERATED,
    /** Сгенерированный файл изменён вручную: анализ его не перезапишет. */
    EDITED,
    /** Файл создан пользователем, служебного заголовка нет. */
    CUSTOM,
}

@Serializable
data class NoteInfo(
    val name: String,
    val path: String,
    val status: NoteStatus,
    /** Новая версия от анализа, ожидающая решения пользователя (FR-3.5). */
    val proposedPath: String? = null,
    val generatedAt: Long? = null,
    val model: String? = null,
)

@Serializable
data class AnalysisResult(
    val serviceId: String,
    val written: List<String> = emptyList(),
    val proposed: List<String> = emptyList(),
    /** Утверждения, удалённые из-за ссылок на несуществующие файлы (FR-3.3). */
    val removedClaims: Int = 0,
    val error: String? = null,
)

@Serializable
data class ServiceSettingsRequest(val keepNotesInGit: Boolean)

@Serializable
data class ProjectSettingsRequest(val localOnly: Boolean)

// ---------- Факты о сервисе (без LLM) ----------

@Serializable
data class Dependency(
    val group: String,
    val artifact: String,
    val version: String? = null,
    /** `implementation`, `testImplementation`, `compile` (Maven) … */
    val configuration: String,
    /** Файл сборки, где объявлена зависимость. */
    val file: String,
)

@Serializable
data class PackageFacts(val name: String, val files: Int, val kinds: Map<SymbolKind, Int> = emptyMap())

@Serializable
data class Endpoint(val method: String, val path: String, val handler: String, val file: String, val line: Int)

@Serializable
data class ServiceFacts(
    val serviceId: String,
    val name: String,
    val buildTool: String? = null,
    val languages: Map<String, Int> = emptyMap(),
    val javaVersion: String? = null,
    val kotlinVersion: String? = null,
    val springBootVersion: String? = null,
    val dependencies: List<Dependency> = emptyList(),
    val technologies: List<String> = emptyList(),
    val packages: List<PackageFacts> = emptyList(),
    /** Типы по видам: полные имена, не больше 30 на вид. */
    val typesByKind: Map<SymbolKind, List<String>> = emptyMap(),
    val endpoints: List<Endpoint> = emptyList(),
    /** Обработчики сообщений: «topic → Класс.метод». */
    val listeners: List<String> = emptyList(),
    val scheduled: List<String> = emptyList(),
    val mainClass: String? = null,
    val configFiles: List<String> = emptyList(),
    val migrations: List<String> = emptyList(),
    val testFiles: Int = 0,
    /** Аннотации и базовые классы тестов с числом файлов: `@WebMvcTest` → 3. */
    val testAnnotations: Map<String, Int> = emptyMap(),
)
