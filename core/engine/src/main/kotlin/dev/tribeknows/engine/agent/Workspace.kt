package dev.tribeknows.engine.agent

import dev.tribeknows.engine.code.CodeFiles
import dev.tribeknows.engine.code.CodeIndexer
import dev.tribeknows.protocol.ChangeSet
import dev.tribeknows.protocol.FileAction
import dev.tribeknows.protocol.FileChange
import dev.tribeknows.protocol.Service
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.ByteBuffer

/** Ошибка инструмента: текст уходит модели, чтобы она поправила вызов. */
class ToolException(message: String) : RuntimeException(message)

/**
 * Файлы, доступные агенту (FR-11.6), и его изменения поверх диска (FR-11.3).
 *
 * Читать можно файлы всех сервисов проекта, писать — только в сервис [home]. Пути — от корня сервиса.
 * Не читаются и не пишутся: выход за корень, служебные каталоги (`.git`, `build`, `.idea`…),
 * исключённое `.gitignore` и `.tribeignore`, файлы с секретами, двоичные и больше мегабайта.
 * Заметки сервиса в `.tribe` читать можно. Путь сверяется по реальным именам на диске: на macOS и Windows
 * `.ENV` — это `.env`, и проверки по имени иначе обходятся сменой регистра. Папки вложенных сервисов
 * принадлежат им: из своего сервиса агент туда не заходит.
 *
 * Изменения не пишутся на диск: они копятся в памяти, и последующие чтения уже видят их.
 */
class Workspace(
    val home: Service,
    /** Все сервисы проекта, включая [home]. */
    val services: List<Service>,
    /** Корни сервисов (любых проектов), лежащих внутри данного: их файлы принадлежат им. */
    private val nestedRoots: (Service) -> Set<Path> = { emptySet() },
) {
    private val roots: Map<String, Path> = services.associate { it.id to Path.of(it.rootPath).toAbsolutePath().normalize() }
    private val nested = HashMap<String, Set<Path>>()

    private fun nestedOf(service: Service): Set<Path> =
        nested.getOrPut(service.id) { nestedRoots(service).map { it.toAbsolutePath().normalize() }.toSet() }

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
        checkAllowed(service, file, relative)
        return file
    }

    /** Путь для записи: только свой сервис, и туда же, куда можно читать. */
    fun writable(path: String): Path {
        val (file, relative) = resolve(home, path)
        checkAllowed(home, file, relative)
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
        return utf8(bytes) ?: throw ToolException("Файл не в UTF-8: агент такие не читает и не правит, иначе испортит символы")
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

    /**
     * Поправка из предыдущего набора изменений этого диалога: агент продолжает с того места, где остановился.
     * Файл, изменившийся на диске после того набора (правка руками, `git pull`), не переносится — иначе
     * новый набор незаметно откатил бы эти изменения. Возвращает такие файлы.
     */
    fun seed(previous: ChangeSet?): List<String> {
        if (previous == null || previous.serviceId != home.id) return emptyList()
        val stale = ArrayList<String>()
        for (f in previous.files) {
            val file = runCatching { writable(f.path) }.getOrNull() ?: continue
            val disk = runCatching { diskText(file) }.getOrElse { stale += f.path; continue }
            val target = if (f.action == FileAction.DELETE) null else f.content
            // Набор уже применён — переносить нечего
            if (disk == target) continue
            val base = if (f.action == FileAction.CREATE) null else f.baseHash
            val unchanged = if (f.action == FileAction.CREATE) disk == null else base == null || disk != null && hash(disk) == base
            if (!unchanged) {
                stale += f.path
                continue
            }
            if (target == null) delete(file) else write(file, target)
        }
        return stale
    }

    /** Файлы сервиса по правилам индекса, с созданными агентом и без удалённых им. */
    fun files(service: Service): List<String> {
        val root = root(service)
        val onDisk = CodeFiles.list(root, nestedOf(service)).filter { !it.isNote }.map { it.path.toAbsolutePath().normalize() }
        val all = LinkedHashSet<Path>(onDisk)
        overlay.forEach { (p, e) -> if (p.startsWith(root)) { if (e.content == null) all.remove(p) else all.add(p) } }
        return all.map { relative(service, it) }.sorted()
    }

    /** Файлы по шаблону: `**` и `*` как в glob; шаблон без `/` сравнивается с именем файла. */
    fun find(service: Service, pattern: String): List<String> {
        val p = pattern.trim().removePrefix("./").ifEmpty { "**" }
        // Шаблон с множеством звёздочек на длинных путях перебирается очень долго
        if (p.length > 300 || p.count { it == '*' } > 8) throw ToolException("Слишком сложный шаблон: не больше 8 звёздочек и 300 знаков")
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
            FileChange(
                rel, file.toString(), action, purpose(action), content,
                if (e.content == null) emptyList() else problems(rel, content),
                baseHash = e.original?.let(::hash),
            )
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

    private fun hash(text: String) = CodeIndexer.sha256(text.toByteArray())

    private fun dropIfUnchanged(file: Path, entry: Entry) {
        if (entry.content == entry.original) overlay.remove(file)
    }

    /** Текст файла на диске теми же правилами, что и [read]: исходный текст не должен теряться молча. */
    private fun diskText(file: Path): String? {
        if (!Files.isRegularFile(file)) return null
        val bytes = Files.readAllBytes(file)
        return utf8(bytes) ?: throw ToolException("Файл не в UTF-8: агент такие не правит")
    }

    private fun utf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        null
    }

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
        // Путь проходится по частям с реальными именами на диске: ссылка (в том числе висячая) не выводит
        // за корень, а `.ENV` или `.GIT` превращаются в настоящие `.env` и `.git` для проверок по имени
        val rootReal = runCatching { root.toRealPath() }.getOrElse { throw ToolException("Папки сервиса ${service.name} нет") }
        var current = rootReal
        for (part in root.relativize(file)) {
            val next = current.resolve(part.toString())
            current = if (Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
                val real = runCatching { next.toRealPath() }.getOrElse { throw ToolException("Путь $path ведёт по ссылке в никуда") }
                if (!real.startsWith(rootReal)) throw ToolException("Путь $path ведёт за пределы сервиса")
                real
            } else next
        }
        val relative = rootReal.relativize(current).toString().replace('\\', '/')
        if (relative.isEmpty()) throw ToolException("Путь $path — корень сервиса, а не файл")
        return root.resolve(relative) to relative
    }

    private fun checkAllowed(service: Service, file: Path, relative: String) {
        nestedOf(service).firstOrNull { file.startsWith(it) }?.let { inner ->
            val owner = services.firstOrNull { roots[it.id] == inner }
            throw ToolException(
                "$relative принадлежит вложенному сервису" + if (owner != null) " ${owner.name}: читайте его с service=${owner.name}" + (if (service.id == home.id) "; менять его из этого запроса нельзя" else "") else " другого проекта: агенту он недоступен",
            )
        }
        val parts = relative.split('/')
        if (parts.dropLast(1).any { CodeFiles.isSkippedDir(it) } || parts.last().equals(".git", ignoreCase = true)) {
            throw ToolException("$relative — служебный каталог (сборка, VCS или настройки IDE): агент туда не заглядывает")
        }
        if (CodeFiles.isSecret(relative)) throw ToolException("$relative может содержать секреты: агент такие файлы не читает и не пишет")
        if (CodeFiles.isIgnored(root(service), relative)) throw ToolException("$relative исключён .gitignore или .tribeignore")
    }
}
