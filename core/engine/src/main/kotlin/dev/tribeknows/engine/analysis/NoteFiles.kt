package dev.tribeknows.engine.analysis

import dev.tribeknows.engine.code.CodeIndexer
import dev.tribeknows.protocol.NoteInfo
import dev.tribeknows.protocol.NoteStatus
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.ZoneId

/**
 * Файлы заметок `.tribe/<имя>.md`. Первая строка сгенерированной заметки — служебный заголовок
 * с моделью, датой и хешем текста. Если текст не совпадает с хешем, заметку правил человек,
 * и повторный анализ кладёт новую версию рядом, в `.tribe/.proposed/`, на подтверждение (FR-3.5).
 */
object NoteFiles {
    const val DIR = ".tribe"
    const val PROPOSED_DIR = ".proposed"
    private val HEADER = Regex("""^<!--\s*tribe:generated\s+(.*?)\s*-->\s*$""")
    private val ATTR = Regex("""(\w+)="([^"]*)"""")

    data class Parsed(val attributes: Map<String, String>?, val body: String)

    fun notePath(root: Path, name: String): Path = root.resolve(DIR).resolve("$name.md")
    /**
     * Текст заметки для модели или null. Ссылка не читается: заметки бывают в git, и ссылка
     * `.tribe/guidelines.md -> ~/.ssh/id_ed25519` отправила бы ключ в запрос к модели.
     */
    fun readNote(root: Path, name: String): String? {
        val f = notePath(root, name)
        if (!Files.isRegularFile(f, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null
        val dir = runCatching { root.resolve(DIR).toRealPath() }.getOrNull() ?: return null
        val real = runCatching { f.toRealPath() }.getOrNull() ?: return null
        if (real.parent != dir) return null
        return runCatching { Files.readString(f) }.getOrNull()
    }

    fun proposedPath(root: Path, name: String): Path = root.resolve(DIR).resolve(PROPOSED_DIR).resolve("$name.md")

    fun parse(text: String): Parsed {
        val normalized = text.replace("\r\n", "\n")
        val first = normalized.substringBefore('\n')
        val m = HEADER.find(first) ?: return Parsed(null, normalized)
        val attrs = ATTR.findAll(m.groupValues[1]).associate { it.groupValues[1] to it.groupValues[2] }
        return Parsed(attrs, normalized.substringAfter('\n', ""))
    }

    /** Хеш текста без заголовка; пробелы в конце строк и пустые строки в конце не учитываются. */
    fun hash(body: String): String =
        CodeIndexer.sha256(body.lines().joinToString("\n") { it.trimEnd() }.trimEnd().toByteArray())

    fun compose(body: String, model: String, date: LocalDate = LocalDate.now(ZoneId.systemDefault())): String {
        val clean = body.trim() + "\n"
        return "<!-- tribe:generated model=\"$model\" date=\"$date\" hash=\"${hash(clean)}\" -->\n$clean"
    }

    fun status(text: String): NoteStatus {
        val p = parse(text)
        val stored = p.attributes?.get("hash") ?: return NoteStatus.CUSTOM
        return if (stored == hash(p.body)) NoteStatus.GENERATED else NoteStatus.EDITED
    }

    /** Можно ли перезаписать заметку: её нет или она не менялась после генерации. */
    fun canOverwrite(root: Path, name: String): Boolean {
        val f = notePath(root, name)
        return !Files.exists(f) || status(Files.readString(f)) == NoteStatus.GENERATED
    }

    /** Записывает новую версию; правленую заметку не трогает и возвращает путь предложенной версии. */
    fun write(root: Path, name: String, content: String): WriteResult {
        val target = notePath(root, name)
        Files.createDirectories(target.parent)
        if (canOverwrite(root, name)) {
            atomicWrite(target, content)
            Files.deleteIfExists(proposedPath(root, name))
            return WriteResult(target, proposed = false)
        }
        val proposed = proposedPath(root, name)
        Files.createDirectories(proposed.parent)
        atomicWrite(proposed, content)
        return WriteResult(proposed, proposed = true)
    }

    data class WriteResult(val path: Path, val proposed: Boolean)

    /** Принять предложенную версию: она заменяет заметку (ручные правки уходят — пользователь видел diff). */
    fun accept(root: Path, name: String): Path? {
        val proposed = proposedPath(root, name)
        if (!Files.isRegularFile(proposed)) return null
        val target = notePath(root, name)
        Files.move(proposed, target, StandardCopyOption.REPLACE_EXISTING)
        return target
    }

    fun reject(root: Path, name: String): Boolean = Files.deleteIfExists(proposedPath(root, name))

    fun info(root: Path, name: String): NoteInfo? {
        val f = notePath(root, name)
        val proposed = proposedPath(root, name).takeIf { Files.isRegularFile(it) }
        if (!Files.isRegularFile(f)) {
            return proposed?.let { NoteInfo(name, f.toString(), NoteStatus.GENERATED, it.toString()) }
        }
        val text = Files.readString(f)
        val p = parse(text)
        return NoteInfo(
            name = name,
            path = f.toString(),
            status = status(text),
            proposedPath = proposed?.toString(),
            generatedAt = p.attributes?.get("date")?.let { runCatching { LocalDate.parse(it).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() }.getOrNull() },
            model = p.attributes?.get("model"),
        )
    }

    private fun atomicWrite(target: Path, content: String) {
        val tmp = target.resolveSibling(target.fileName.toString() + ".tmp")
        Files.writeString(tmp, content)
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}

/**
 * Проверка ссылок на код в тексте модели (FR-3.3). Путь в обратных кавычках, в ссылке Markdown или просто в тексте
 * сверяется со списком файлов сервиса: существующий превращается в ссылку на файл, по имени файла достраивается полный путь,
 * а строка, где все ссылки ведут в никуда, удаляется — это выдуманное утверждение.
 */
class RefChecker(files: Collection<String>) {
    private val all = files.toSet()
    private val byName = files.groupBy { it.substringAfterLast('/') }

    data class Result(val text: String, val removedLines: Int, val validRefs: Int, val invalidRefs: Int)

    fun resolve(raw: String): String? {
        val p = raw.trim().trim('`', '"', '\'').removePrefix("./").substringBefore('#').replace(Regex(":\\d+(-\\d+)?$"), "")
        if (p in all) return p
        // Модель могла начать путь с имени сервиса или опустить начало пути
        all.firstOrNull { p.endsWith("/$it") }?.let { return it }
        val tail = all.filter { it.endsWith("/$p") }
        if (tail.size == 1) return tail.single()
        // Имя файла уникально в сервисе — модель ошиблась только в каталоге, класс настоящий
        byName[p.substringAfterLast('/')]?.singleOrNull()?.let { return it }
        // Путь без расширения: `src/main/java/com/example/Foo`
        if (!p.substringAfterLast('/').contains('.')) {
            for (ext in listOf(".java", ".kt")) resolve(p + ext)?.let { return it }
        }
        return null
    }

    /**
     * @param linkPrefix путь от папки заметки до корня сервиса (`../` для `.tribe/`); `null` — оставить пути как есть
     */
    fun check(markdown: String, linkPrefix: String? = "../"): Result {
        var removed = 0
        var valid = 0
        var invalid = 0
        val out = ArrayList<String>()
        var inFence = false
        for (line in markdown.replace("\r\n", "\n").lines()) {
            if (line.trimStart().startsWith("```")) {
                inFence = !inFence
                out += line
                continue
            }
            if (inFence) {
                out += line
                continue
            }
            val refs = REF.findAll(line).toList()
            if (refs.isEmpty()) {
                out += line
                continue
            }
            var lineValid = 0
            var lineInvalid = 0
            val rewritten = StringBuilder()
            var last = 0
            for (m in refs) {
                rewritten.append(line, last, m.range.first)
                val target = m.groups[2]?.value ?: m.groups[3]?.value ?: m.groups[4]?.value ?: m.groups[5]?.value ?: m.value
                val resolved = resolve(target)
                if (resolved != null) {
                    lineValid++
                    val label = m.groups[1]?.value?.takeIf { m.groups[2] != null } ?: "`${resolved.substringAfterLast('/')}`"
                    rewritten.append(if (linkPrefix != null) "[$label]($linkPrefix$resolved)" else "`$resolved`")
                } else {
                    lineInvalid++
                }
                last = m.range.last + 1
            }
            rewritten.append(line.substring(last))
            valid += lineValid
            invalid += lineInvalid
            if (lineValid == 0) {
                // Все ссылки строки выдуманы — удаляем утверждение целиком
                removed++
                continue
            }
            out += tidy(rewritten.toString())
        }
        return Result(out.joinToString("\n").replace(Regex("\n{3,}"), "\n\n"), removed, valid, invalid)
    }

    /** Убирает следы удалённых ссылок: пустые скобки, повисшие запятые. */
    private fun tidy(line: String): String = line
        .replace(Regex("\\(\\s*[,;]?\\s*\\)"), "")
        .replace(Regex(",\\s*(?=,)"), "")
        .replace(Regex("^(\\s*(?:[-*]\\s+)?)[,;]\\s*"), "$1")
        .replace(Regex("[\\s,;]+$"), "")
        .replace(Regex("\\s+([,.;])"), "$1")
        .replace(Regex("[,;]+(?=[.:])"), "")
        .replace(Regex("\\s+(?:и|или|and|or)(?=[.,;:]|$)"), "")

    companion object {
        private const val EXT = "java|kt|kts|xml|ya?ml|properties|sql|gradle|toml|md|json|proto|graphqls?|conf"

        /**
         * 1–2: ссылка Markdown `[текст](путь)`; 3: путь в обратных кавычках; 4: путь в тексте.
         * В обратных кавычках путь должен содержать `/` или расширение, чтобы не цеплять имена классов.
         */
        private val REF = Regex(
            """\[([^\]]+)]\(((?!https?:)[^)\s]+\.(?:$EXT)(?:#[^)]*)?)\)""" +
                """|`((?:[\w.-]+/)*[\w.-]+\.(?:$EXT)(?::\d+(?:-\d+)?)?)`""" +
                """|(?<![\w/`\[])((?:[\w.-]+/)+[\w.-]+\.(?:$EXT))(?::\d+(?:-\d+)?)?(?![\w`])""" +
                // Путь к классу без расширения: `src/main/java/com/example/Foo` или (src/main/kotlin/…/Foo)
                """|[`(]((?:[\w-]+/){3,}[A-Z]\w*)[`)]""",
        )
    }
}
