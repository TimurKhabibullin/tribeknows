package dev.tribeknows.engine.agent

import dev.tribeknows.engine.code.CodeFiles
import dev.tribeknows.protocol.ChangeSet
import dev.tribeknows.protocol.FileAction
import dev.tribeknows.protocol.FileChange
import dev.tribeknows.protocol.Service
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** Ошибка инструмента: текст уходит модели, чтобы она поправила вызов. */
class ToolException(message: String) : RuntimeException(message)

/**
 * Файлы, доступные агенту (FR-11.6), и его изменения поверх диска (FR-11.3).
 *
 * Читать можно файлы всех сервисов проекта, писать — только в сервис [home]. Пути — от корня сервиса.
 * Не читаются и не пишутся: выход за корень, служебные каталоги (`.git`, `build`, `.idea`…),
 * исключённое `.gitignore` и `.tribeignore`, файлы с секретами, двоичные и больше мегабайта.
 * Заметки сервиса в `.tribe` читать можно.
 *
 * Изменения не пишутся на диск: они копятся в памяти, и последующие чтения уже видят их.
 */
class Workspace(
    val home: Service,
    /** Все сервисы проекта, включая [home]. */
    val services: List<Service>,
) {
    private val roots: Map<String, Path> = services.associate { it.id to Path.of(it.rootPath).toAbsolutePath().normalize() }
    private val homeRoot: Path = roots.getValue(home.id)

    private class Entry(val original: String?, var content: String?)

    /** Изменённые файлы по абсолютному пути; `content == null` — файл удалён. */
    private val overlay = LinkedHashMap<Path, Entry>()

    /** Сервис по имени из вызова; без имени — свой. */
    fun service(name: String?): Service {
        if (name.isNullOrBlank()) return home
        return services.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
            ?: throw ToolException("Сервиса «$name» нет в проекте. Есть: ${services.joinToString { it.name }}")
    }

    fun root(service: Service): Path = roots.getValue(service.id)

    /** Путь для чтения: проверен и не выходит за корень сервиса. */
    fun readable(service: Service, path: String): Path {
        val (file, relative) = resolve(service, path)
        if (relative.startsWith(CodeFiles.NOTES_DIR + "/") && relative.endsWith(".md") && relative.count { it == '/' } == 1) return file
        checkAllowed(service, relative)
        return file
    }

    /** Путь для записи: только свой сервис, и туда же, куда можно читать. */
    fun writable(path: String): Path {
        val (file, relative) = resolve(home, path)
        checkAllowed(home, relative)
        if (Files.isDirectory(file)) throw ToolException("$relative — каталог, а не файл")
        return file
    }

    fun relative(service: Service, file: Path): String = root(service).relativize(file).toString().replace('\\', '/')

    /** Текст файла с учётом изменений агента; null — файла нет. */
    fun read(file: Path): String? {
        overlay[file]?.let { return it.content }
        if (!Files.isRegularFile(file)) return null
        val size = Files.size(file)
        if (size > CodeFiles.MAX_FILE_BYTES) throw ToolException("Файл больше ${CodeFiles.MAX_FILE_BYTES / 1_000_000} МБ: агент такие не читает")
        val bytes = Files.readAllBytes(file)
        if (CodeFiles.looksBinary(bytes)) throw ToolException("Двоичный файл")
        return bytes.decodeToString()
    }

    fun write(file: Path, content: String) {
        val entry = overlay.getOrPut(file) { Entry(diskText(file), null) }
        entry.content = content
        dropIfUnchanged(file, entry)
    }

    fun delete(file: Path) {
        if (read(file) == null) throw ToolException("Файла нет")
        val entry = overlay.getOrPut(file) { Entry(diskText(file), null) }
        entry.content = null
        dropIfUnchanged(file, entry)
    }

    /** Поправка из предыдущего набора изменений этого диалога: агент продолжает с того места, где остановился. */
    fun seed(previous: ChangeSet?) {
        if (previous == null || previous.serviceId != home.id) return
        for (f in previous.files) {
            val file = runCatching { writable(f.path) }.getOrNull() ?: continue
            if (f.action == FileAction.DELETE) {
                if (Files.isRegularFile(file)) delete(file)
            } else write(file, f.content)
        }
    }

    /** Файлы сервиса по правилам индекса, с созданными агентом и без удалённых им. */
    fun files(service: Service): List<String> {
        val root = root(service)
        val onDisk = CodeFiles.list(root).filter { !it.isNote }.map { it.path.toAbsolutePath().normalize() }
        val all = LinkedHashSet<Path>(onDisk)
        overlay.forEach { (p, e) -> if (p.startsWith(root)) { if (e.content == null) all.remove(p) else all.add(p) } }
        return all.map { relative(service, it) }.sorted()
    }

    /** Файлы по шаблону: `**` и `*` как в glob; шаблон без `/` сравнивается с именем файла. */
    fun find(service: Service, pattern: String): List<String> {
        val p = pattern.trim().removePrefix("./").ifEmpty { "**" }
        val matcher = try {
            FileSystems.getDefault().getPathMatcher("glob:$p")
        } catch (e: IllegalArgumentException) {
            throw ToolException("Неверный шаблон: ${e.message}")
        }
        return files(service).filter { rel ->
            val path = Path.of(rel)
            matcher.matches(path) || (!p.contains('/') && matcher.matches(path.fileName)) ||
                // `**/X.java` должен находить и файл в корне
                (p.startsWith("**/") && FileSystems.getDefault().getPathMatcher("glob:${p.removePrefix("**/")}").matches(path))
        }
    }

    val hasChanges: Boolean get() = overlay.isNotEmpty()

    /** Изменения агента одним набором (FR-11.3); пути — от корня своего сервиса. */
    fun changes(id: String, title: String, model: String?, problems: (String, String) -> List<String>): ChangeSet {
        val files = overlay.map { (file, e) ->
            val rel = relative(home, file)
            val action = when {
                e.content == null -> FileAction.DELETE
                e.original == null -> FileAction.CREATE
                else -> FileAction.MODIFY
            }
            val content = e.content.orEmpty()
            FileChange(rel, file.toString(), action, purpose(action), content, if (e.content == null) emptyList() else problems(rel, content))
        }
        return ChangeSet(id, home.id, dev.tribeknows.protocol.GenerationKind.AGENT, title, files, model = model)
    }

    /** Текущие тексты изменённых файлов своего сервиса — для предварительной проверки импортов. */
    fun changedTexts(): Map<String, String> =
        overlay.filter { it.value.content != null }.map { (p, e) -> relative(home, p) to e.content!! }.toMap()

    private fun purpose(action: FileAction) = when (action) {
        FileAction.CREATE -> "новый файл"
        FileAction.MODIFY -> "изменён"
        FileAction.DELETE -> "удалить"
    }

    private fun dropIfUnchanged(file: Path, entry: Entry) {
        if (entry.content == entry.original) overlay.remove(file)
    }

    private fun diskText(file: Path): String? =
        if (Files.isRegularFile(file)) runCatching { Files.readString(file) }.getOrNull() else null

    private fun resolve(service: Service, path: String): Pair<Path, String> {
        val root = root(service)
        val raw = path.trim().replace('\\', '/')
        if (raw.isEmpty()) throw ToolException("Пустой путь")
        val file = try {
            val p = Path.of(raw)
            (if (p.isAbsolute) p else root.resolve(raw.removePrefix("./"))).normalize()
        } catch (e: InvalidPathException) {
            throw ToolException("Неверный путь: $path")
        }
        if (!file.startsWith(root) || file == root) {
            throw ToolException("Путь $path вне сервиса ${service.name}: доступны только файлы сервисов проекта, пути — от корня сервиса")
        }
        // Ссылка внутри сервиса может вести наружу
        val real = generateSequence(file) { it.parent }.firstOrNull { Files.exists(it) }
        if (real != null && !real.toRealPath().startsWith(root.toRealPath())) throw ToolException("Путь $path ведёт за пределы сервиса")
        return file to root.relativize(file).toString().replace('\\', '/')
    }

    private fun checkAllowed(service: Service, relative: String) {
        val parts = relative.split('/')
        if (parts.dropLast(1).any { CodeFiles.isSkippedDir(it) } || parts.last() == ".git") {
            throw ToolException("$relative — служебный каталог (сборка, VCS или настройки IDE): агент туда не заглядывает")
        }
        if (CodeFiles.isSecret(relative)) throw ToolException("$relative может содержать секреты: агент такие файлы не читает и не пишет")
        if (CodeFiles.isIgnored(root(service), relative)) throw ToolException("$relative исключён .gitignore или .tribeignore")
    }
}
