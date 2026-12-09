package dev.tribeknows.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

object GenerationPaths {
    /** Потоковая генерация (SSE): контекст, план, файлы, набор изменений. */
    const val GENERATE = "${ApiPaths.BASE}/generate"
}

/** Сценарии FR-7.1, доработка по найденным проблемам (FR-7.6) и изменения агента в чате (FR-11.3). */
@Serializable
enum class GenerationKind { TESTS, CRUD, FREE, FIX, AGENT }

@Serializable
data class GenerateRequest(
    val kind: GenerationKind,
    /** Без сервиса он определяется по [targetPath]. */
    val serviceId: String? = null,
    /** Класс, для которого пишутся тесты, или сущность для CRUD — абсолютный путь. */
    val targetPath: String? = null,
    /** Текст из редактора, если файл не сохранён. */
    val targetText: String? = null,
    /** Метод, для которого нужны тесты; без него — весь класс. */
    val method: String? = null,
    /** Свободный запрос или пожелания к сценарию. */
    val instruction: String? = null,
    /** Для [GenerationKind.FIX]: что было сгенерировано и какие проблемы нашлись. */
    val previous: ChangeSet? = null,
    val problems: List<FileProblem> = emptyList(),
)

@Serializable
/** [DELETE] предлагает только агент: файл удаляется, [FileChange.content] пуст. */
enum class FileAction { CREATE, MODIFY, DELETE }

@Serializable
data class PlannedFile(
    /** Путь от корня сервиса через `/`. */
    val path: String,
    val action: FileAction,
    val purpose: String,
)

@Serializable
data class FileChange(
    val path: String,
    val absolutePath: String,
    val action: FileAction,
    val purpose: String,
    val content: String,
    /** Предварительная проверка без записи на диск (FR-7.6): ссылки на несуществующий код. */
    val problems: List<String> = emptyList(),
    /**
     * SHA-256 текста файла на диске, от которого посчитан [content]; у нового файла — null.
     * По нему агент, продолжая диалог, видит, что файл изменили после этого набора.
     */
    val baseHash: String? = null,
)

/** На что опиралась генерация (FR-7.7). */
@Serializable
data class UsedSource(
    val kind: UsedSourceKind,
    val path: String,
    /** Зачем взят: «образец сервиса», «существующий тест класса»… */
    val reason: String,
)

@Serializable
enum class UsedSourceKind { NOTE, SAMPLE, TARGET, DEPENDENCY }

@Serializable
data class ChangeSet(
    val id: String,
    val serviceId: String,
    val kind: GenerationKind,
    val title: String,
    val files: List<FileChange>,
    val used: List<UsedSource> = emptyList(),
    val model: String? = null,
)

@Serializable
data class FileProblem(val path: String, val line: Int? = null, val message: String)

/** События генерации: поток `POST /generate`, каждое — строка `data:` с JSON. */
@Serializable
sealed interface GenerateEvent {
    @Serializable
    @SerialName("started")
    data class Started(val id: String, val title: String) : GenerateEvent

    @Serializable
    @SerialName("context")
    data class Context(val used: List<UsedSource>) : GenerateEvent

    @Serializable
    @SerialName("planned")
    data class Planned(val files: List<PlannedFile>) : GenerateEvent

    @Serializable
    @SerialName("progress")
    data class Progress(val text: String) : GenerateEvent

    @Serializable
    @SerialName("file")
    data class FileReady(val change: FileChange) : GenerateEvent

    @Serializable
    @SerialName("done")
    data class Done(val changeSet: ChangeSet, val usage: TokenUsage? = null) : GenerateEvent

    @Serializable
    @SerialName("error")
    data class Error(val message: String) : GenerateEvent
}
