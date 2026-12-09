package dev.tribeknows.engine.agent

import dev.tribeknows.engine.analysis.FactsCollector
import dev.tribeknows.engine.analysis.NoteFiles
import dev.tribeknows.engine.analysis.ServiceScan
import dev.tribeknows.engine.generate.ReferenceCheck
import dev.tribeknows.engine.search.SearchService
import dev.tribeknows.llm.LlmTool
import dev.tribeknows.llm.LlmToolCall
import dev.tribeknows.llm.LlmToolParam
import dev.tribeknows.llm.LlmToolParam.Type.BOOLEAN
import dev.tribeknows.llm.LlmToolParam.Type.INTEGER
import dev.tribeknows.protocol.LinkStatus
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.ServiceNotes
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.nio.file.Files
import java.nio.file.Path

/** Итог вызова инструмента: текст уходит модели, [ok] и первая строка — в чат. */
data class ToolOutcome(val ok: Boolean, val text: String)

/**
 * Инструменты агента (FR-11.2): чтение базы знаний и кода (задача 5.4) и правка файлов через
 * набор изменений в памяти с предварительной проверкой после каждой правки (задача 5.5).
 */
internal class AgentTools(
    private val ws: Workspace,
    private val search: SearchService?,
    private val linked: (serviceId: String) -> List<Pair<Service, LinkStatus>>,
    private val nestedRoots: (Service) -> Set<Path>,
) {
    private val scans = HashMap<String, ServiceScan>()

    /** Прочитанные агентом файлы: править существующий файл вслепую нельзя. */
    private val seen = HashSet<Path>()

    val definitions: List<LlmTool> = listOf(
        LlmTool(
            SEARCH, "Search the project's knowledge base: documents, notes and code of this service and its linked services. Returns fragments with their source.",
            listOf(LlmToolParam("query", "What to look for, in words or identifiers")),
        ),
        LlmTool(
            NOTE, "Read a note about a service: ${ServiceNotes.ALL.joinToString()}.",
            listOf(LlmToolParam("name", "Note name"), service()),
        ),
        LlmTool(SERVICES, "List the project's services, their links and which one you can change."),
        LlmTool(
            READ, "Read a file. Lines are numbered; the numbers and the tab after them are not part of the file. Reads up to $READ_LINES lines at a time.",
            listOf(path(), service(), LlmToolParam("from_line", "First line, from 1", INTEGER, false), LlmToolParam("to_line", "Last line", INTEGER, false)),
        ),
        LlmTool(
            FIND, "Find files by a glob pattern, for example **/*Owner*.java or src/main/resources/*.yml.",
            listOf(LlmToolParam("pattern", "Glob pattern; without / it matches file names"), service()),
        ),
        LlmTool(
            GREP, "Find lines containing a text in the service's code and configuration. Case-insensitive.",
            listOf(
                LlmToolParam("text", "Text to find"),
                LlmToolParam("path_pattern", "Only files matching this glob", required = false),
                LlmToolParam("regex", "Treat text as a regular expression", BOOLEAN, false),
                service(),
            ),
        ),
        LlmTool(
            SYMBOL, "Find where a class, interface or method is declared: Owner, OwnerRepository, OwnerResource.findOwner.",
            listOf(LlmToolParam("name", "Class name or Class.method"), service()),
        ),
        LlmTool(
            WRITE, "Create a file or replace its whole content. Changes are proposed to the user, not written to disk; later reads see them.",
            listOf(path(), LlmToolParam("content", "The whole new content of the file")),
        ),
        LlmTool(
            EDIT, "Replace an exact fragment of a file with new text. old_text must appear in the file exactly once, with the same indentation; read the file first.",
            listOf(
                path(),
                LlmToolParam("old_text", "Exact text to replace, a few whole lines"),
                LlmToolParam("new_text", "Text to put instead"),
                LlmToolParam("replace_all", "Replace every occurrence", BOOLEAN, false),
            ),
        ),
        LlmTool(DELETE, "Delete a file. Proposed to the user like other changes.", listOf(path())),
    )

    /** Коротко для чата: инструмент и главный аргумент. */
    fun summary(call: LlmToolCall): String {
        val a = runCatching { args(call) }.getOrNull() ?: return call.name
        val main = listOf("path", "query", "pattern", "text", "name").firstNotNullOfOrNull { a.str(it) }
        val where = a.str("service")?.let { " ($it)" }.orEmpty()
        return if (main == null) call.name else "${call.name} ${main.take(120)}$where"
    }

    fun run(call: LlmToolCall): ToolOutcome = try {
        val a = args(call)
        ToolOutcome(
            true,
            when (call.name) {
                SEARCH -> search(a.required("query"))
                NOTE -> note(a.required("name"), ws.service(a.str("service")))
                SERVICES -> services()
                READ -> read(ws.service(a.str("service")), a.required("path"), a.int("from_line"), a.int("to_line"))
                FIND -> find(ws.service(a.str("service")), a.required("pattern"))
                GREP -> grep(ws.service(a.str("service")), a.required("text"), a.str("path_pattern"), a.bool("regex") == true)
                SYMBOL -> symbol(ws.service(a.str("service")), a.required("name"))
                WRITE -> write(a.required("path"), a.raw("content") ?: throw ToolException("Нет параметра content"))
                EDIT -> edit(a.required("path"), a.raw("old_text") ?: throw ToolException("Нет параметра old_text"), a.raw("new_text") ?: "", a.bool("replace_all") == true)
                DELETE -> delete(a.required("path"))
                else -> throw ToolException("Инструмента ${call.name} нет. Есть: ${definitions.joinToString { it.name }}")
            },
        )
    } catch (e: ToolException) {
        ToolOutcome(false, "Ошибка: ${e.message}")
    } catch (e: Exception) {
        // Нет прав на файл, сервис удалён во время работы и т. п.: модель узнаёт об ошибке и продолжает
        if (e is kotlinx.coroutines.CancellationException) throw e
        ToolOutcome(false, "Ошибка: ${e.message ?: e.javaClass.simpleName}")
    }

    /** Предварительная проверка файла (FR-7.6): импорты классов сервиса и вызовы его методов. */
    fun problems(relative: String, content: String): List<String> {
        if (!relative.endsWith(".java") && !relative.endsWith(".kt")) return emptyList()
        val check = ReferenceCheck(scan(ws.home))
        // Классы из других изменённых файлов существуют — набор применяется целиком
        ws.changedTexts().forEach { (p, text) -> if (p != relative) check.addGenerated(p, text) }
        check.addGenerated(relative, content)
        return runCatching { check.check(relative, content) }.getOrDefault(emptyList())
    }

    // ---------- Чтение ----------

    private fun search(query: String): String {
        val s = search ?: throw ToolException("Поиск по базе знаний недоступен")
        val result = s.search(query, s.scopesFor(ws.home.projectId, ws.home.id), limit = 8)
        if (result.hits.isEmpty()) return "Ничего не найдено"
        return result.hits.mapIndexed { i, h ->
            val l = h.link
            val lines = if (l.lineStart != null) ":${l.lineStart}-${l.lineEnd ?: l.lineStart}" else l.page?.let { " стр. $it" }.orEmpty()
            val from = l.serviceName?.let { " [сервис $it]" }.orEmpty()
            val where = (l.symbol ?: l.headingPath.joinToString(" › ")).takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
            "[${i + 1}] ${l.path}$lines$from$where\n${h.text.trim().take(HIT_CHARS)}"
        }.joinToString("\n\n")
    }

    private fun note(name: String, service: Service): String {
        val n = name.trim().removeSuffix(".md").lowercase()
        if (n !in ServiceNotes.ALL) throw ToolException("Заметки «$name» нет. Есть: ${ServiceNotes.ALL.joinToString()}")
        val text = NoteFiles.readNote(ws.root(service), n) ?: return "У сервиса ${service.name} нет заметки $n: анализ ещё не запускался"
        return NoteFiles.parse(text).body.trim().take(NOTE_CHARS)
    }

    private fun services(): String = ws.services.joinToString("\n") { s ->
        val own = if (s.id == ws.home.id) " — этот сервис, менять можно только его" else ""
        val links = linked(s.id).joinToString { (o, st) -> o.name + if (st == LinkStatus.PROPOSED) " (предложена)" else "" }
        "- ${s.name}$own" + if (links.isNotEmpty()) "; связан с: $links" else ""
    }

    private fun read(service: Service, path: String, from: Int?, to: Int?): String {
        val file = ws.readable(service, path)
        val text = ws.read(file) ?: run {
            val same = ws.find(service, "**/" + path.substringAfterLast('/')).take(5)
            throw ToolException("Файла ${ws.relative(service, file)} нет." + if (same.isNotEmpty()) " С таким именем есть: ${same.joinToString()}" else " Найдите путь через $FIND")
        }
        val lines = text.lines()
        val start = (from ?: 1).coerceIn(1, maxOf(1, lines.size))
        val end = minOf(to ?: (start + READ_LINES - 1), start + READ_LINES - 1, lines.size)
        val rel = ws.relative(service, file)
        seen.add(file)
        val header = "$rel: ${lines.size} строк" + if (start > 1 || end < lines.size) ", показаны $start–$end" else ""
        val body = (start..end).joinToString("\n") { "$it\t${lines[it - 1]}" }
        return "$header\n$body".take(READ_CHARS)
    }

    private fun find(service: Service, pattern: String): String {
        var found = ws.find(service, pattern)
        // Модель часто угадывает путь целиком: ищем файл с тем же именем в любом каталоге
        val name = pattern.trim().substringAfterLast('/')
        if (found.isEmpty() && name.isNotEmpty() && name.none { it in "*?[{" }) {
            found = ws.find(service, "**/$name")
            if (found.isNotEmpty()) return "Пути $pattern нет, но есть файлы с таким именем:\n" + found.take(LIST_LIMIT).joinToString("\n")
        }
        if (found.isEmpty()) return "Файлов по шаблону $pattern нет. Попробуйте **/ИмяФайла.java или $GREP"
        return found.take(LIST_LIMIT).joinToString("\n") + if (found.size > LIST_LIMIT) "\n… и ещё ${found.size - LIST_LIMIT}" else ""
    }

    private fun grep(service: Service, text: String, pathPattern: String?, regex: Boolean): String {
        if (text.isBlank()) throw ToolException("Пустой текст для поиска")
        if (text.length > MAX_PATTERN) throw ToolException("Слишком длинный текст для поиска: не больше $MAX_PATTERN знаков")
        val pattern = if (regex) {
            runCatching { Regex(text, RegexOption.IGNORE_CASE) }.getOrElse { throw ToolException("Неверное регулярное выражение: ${it.message}") }
        } else Regex(Regex.escape(text), RegexOption.IGNORE_CASE)
        val files = if (pathPattern.isNullOrBlank()) ws.files(service) else ws.find(service, pathPattern)
        val out = ArrayList<String>()
        var total = 0
        // Регулярное выражение модели может перебирать экспоненциально долго: поиск ограничен по времени
        val deadline = System.nanoTime() + GREP_NANOS
        for (rel in files) {
            val content = runCatching { ws.read(ws.readable(service, rel)) }.getOrNull() ?: continue
            content.lineSequence().forEachIndexed { i, line ->
                if (pattern.containsMatchIn(TimedChars(line, deadline))) {
                    total++
                    if (out.size < GREP_LIMIT) out += "$rel:${i + 1}: ${line.trim().take(200)}"
                }
            }
        }
        if (total == 0) return "Не найдено: $text"
        return out.joinToString("\n") + if (total > out.size) "\n… всего совпадений: $total" else ""
    }

    private fun symbol(service: Service, name: String): String {
        val query = name.trim().removeSuffix("()")
        val type = query.substringBefore('.')
        val member = query.substringAfter('.', "").takeIf { it.isNotEmpty() }
        val scan = scan(service)
        val found = ArrayList<String>()
        for (f in scan.code) {
            if (member == null) {
                f.parsed.types.filter { it.name.equals(type, ignoreCase = true) }.forEach { t ->
                    val declaration = t.signature.lines().joinToString(" ") { it.trim() }.trim().removeSuffix("{").trim()
                    found += "${f.relative}:${t.lineStart}-${t.lineEnd}  ${declaration.take(200)}" +
                        t.members.take(MEMBERS).joinToString("") { "\n  · ${it.trim().take(160)}" }
                }
            } else {
                val chunks = f.parsed.chunks.filter { c -> c.symbol?.let { it.equals(query, ignoreCase = true) || it.endsWith(".$member", ignoreCase = true) && it.startsWith(type, ignoreCase = true) } == true }
                chunks.forEach { c -> found += "${f.relative}:${c.lineStart}-${c.lineEnd}  ${c.symbol}" }
                // Маленький класс нарезан одним фрагментом: метод ищется по строкам объявления внутри класса
                if (chunks.isEmpty()) f.parsed.types.filter { it.name.equals(type, ignoreCase = true) }.forEach { t ->
                    val declaration = Regex("^\\s*[\\w<>\\[\\],.?@ ]*\\b${Regex.escape(member)}\\s*\\(", RegexOption.IGNORE_CASE)
                    val lines = f.text.lines()
                    (t.lineStart..minOf(t.lineEnd, lines.size)).filter { n ->
                        val line = lines[n - 1]
                        declaration.containsMatchIn(line) && !line.trimStart().startsWith("return") && !line.trimEnd().endsWith(";")
                    }.forEach { n -> found += "${f.relative}:$n  ${t.name}: ${lines[n - 1].trim().removeSuffix("{").trim()}" }
                }
            }
        }
        if (found.isEmpty()) return "Объявления $name не найдено. Попробуйте $GREP"
        return found.take(SYMBOL_LIMIT).joinToString("\n")
    }

    // ---------- Правка ----------

    private fun write(path: String, content: String): String {
        val file = ws.writable(path)
        val existed = ws.read(file) != null
        if (existed) requireSeen(file)
        ws.write(file, content)
        // Свой текст модель знает: дальше файл можно править без повторного чтения
        seen.add(file)
        val rel = ws.relative(ws.home, file)
        return "${if (existed) "Изменён" else "Создан"} $rel (${content.lines().size} строк) — в наборе изменений, на диск не записан.\n" + checked(rel, content)
    }

    private fun edit(path: String, oldText: String, newText: String, all: Boolean): String {
        val file = ws.writable(path)
        val rel = ws.relative(ws.home, file)
        val content = ws.read(file) ?: throw ToolException("Файла $rel нет: новый файл создаётся через $WRITE")
        requireSeen(file)
        if (oldText.isEmpty()) throw ToolException("Пустой old_text: для нового файла — $WRITE")
        val count = occurrences(content, oldText)
        val updated = when {
            count == 1 || (count > 1 && all) -> content.replace(oldText, newText)
            count > 1 -> throw ToolException("Фрагмент встречается в $rel $count раз: добавьте в old_text соседние строки или передайте replace_all")
            // Слабые модели теряют отступы: сравнение строк без пробелов по краям
            else -> looseReplace(content, oldText, newText)
                ?: throw ToolException("Фрагмент не найден в $rel: old_text должен быть точной копией строк файла, без номеров." + similar(content, oldText))
        }
        ws.write(file, updated)
        return "Изменён $rel — в наборе изменений, на диск не записан.\n" + checked(rel, updated)
    }

    private fun delete(path: String): String {
        val file = ws.writable(path)
        ws.delete(file)
        return "Удаление ${ws.relative(ws.home, file)} добавлено в набор изменений"
    }

    private fun requireSeen(file: Path) {
        if (file !in seen) throw ToolException("Сначала прочитайте ${ws.relative(ws.home, file)} через $READ: файл правится только после чтения")
    }

    /** Строки файла, больше всего похожие на ненайденный фрагмент: модель видит настоящий текст. */
    private fun similar(content: String, oldText: String): String {
        val words = Regex("[A-Za-z_][A-Za-z0-9_]{3,}").findAll(oldText).map { it.value }.toSet()
        if (words.isEmpty()) return ""
        val lines = content.lines()
        val best = lines.indices.map { i -> i to words.count { lines[i].contains(it) } }.filter { it.second > 0 }
            .sortedByDescending { it.second }.take(2).map { it.first }.sorted()
        if (best.isEmpty()) return ""
        return " Похожие места в файле:\n" + best.joinToString("\n…\n") { i ->
            (maxOf(0, i - 2)..minOf(lines.lastIndex, i + 2)).joinToString("\n") { n -> "${n + 1}\t${lines[n]}" }
        }
    }

    private fun checked(rel: String, content: String): String {
        val found = problems(rel, content)
        return if (found.isEmpty()) "Предварительная проверка: проблем не найдено."
        else "Предварительная проверка нашла проблемы — исправьте их:\n" + found.joinToString("\n") { "- $it" }
    }

    private fun occurrences(text: String, part: String): Int {
        var n = 0
        var i = text.indexOf(part)
        while (i >= 0) { n++; i = text.indexOf(part, i + part.length) }
        return n
    }

    /** Замена по строкам без учёта пробелов по краям; только если такой блок строк один. */
    private fun looseReplace(content: String, oldText: String, newText: String): String? {
        val lines = content.lines()
        val want = oldText.trim('\n').lines().map { it.trim() }
        if (want.isEmpty() || want.all { it.isEmpty() }) return null
        val starts = (0..lines.size - want.size).filter { i -> want.indices.all { j -> lines[i + j].trim() == want[j] } }
        if (starts.size != 1) return null
        val i = starts.single()
        val body = newText.trim('\n')
        // Пустой new_text удаляет строки целиком, без пустой строки на их месте
        val newLines = if (body.isEmpty()) emptyList() else body.lines()
        // Модель потеряла отступ: все новые строки сдвигаются на разницу с отступом файла, вложенность сохраняется
        val fileIndent = lines[i].takeWhile { it == ' ' || it == '\t' }
        val newIndent = newLines.firstOrNull { it.isNotBlank() }?.takeWhile { it == ' ' || it == '\t' }.orEmpty()
        val replacement = if (fileIndent.length > newIndent.length && fileIndent.startsWith(newIndent)) {
            val add = fileIndent.substring(newIndent.length)
            newLines.map { if (it.isBlank()) it else add + it }
        } else newLines
        return (lines.subList(0, i) + replacement + lines.subList(i + want.size, lines.size)).joinToString("\n")
    }

    /** Строка для регулярного выражения, которая прерывает поиск после [deadline]. */
    private class TimedChars(private val text: CharSequence, private val deadline: Long) : CharSequence {
        override val length get() = text.length
        override fun get(index: Int): Char {
            if (System.nanoTime() > deadline) throw ToolException("Поиск слишком долгий: упростите регулярное выражение или сузьте path_pattern")
            return text[index]
        }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = TimedChars(text.subSequence(startIndex, endIndex), deadline)
        override fun toString() = text.toString()
    }

    private fun scan(service: Service): ServiceScan = scans.getOrPut(service.id) { FactsCollector.scan(service, nestedRoots(service)) }

    // ---------- Аргументы ----------

    private fun args(call: LlmToolCall): JsonObject = runCatching { json.parseToJsonElement(call.arguments.ifBlank { "{}" }) }
        .getOrNull() as? JsonObject ?: throw ToolException("Аргументы ${call.name} — не JSON-объект: ${call.arguments.take(200)}")

    private fun JsonObject.raw(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.str(name: String): String? = raw(name)?.trim()?.takeIf { it.isNotEmpty() }
    private fun JsonObject.required(name: String): String = str(name) ?: throw ToolException("Нет параметра $name")
    private fun JsonObject.int(name: String): Int? = (this[name] as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.trim()?.toIntOrNull() }
    private fun JsonObject.bool(name: String): Boolean? = (this[name] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull() }

    companion object {
        const val SEARCH = "search_knowledge"
        const val NOTE = "get_note"
        const val SERVICES = "list_services"
        const val READ = "read_file"
        const val FIND = "find_files"
        const val GREP = "grep"
        const val SYMBOL = "find_symbol"
        const val WRITE = "write_file"
        const val EDIT = "edit_file"
        const val DELETE = "delete_file"

        val WRITE_TOOLS = setOf(WRITE, EDIT, DELETE)

        private const val READ_LINES = 250
        private const val READ_CHARS = 20_000
        private const val HIT_CHARS = 700
        private const val NOTE_CHARS = 8_000
        private const val LIST_LIMIT = 100
        private const val GREP_LIMIT = 60
        private const val SYMBOL_LIMIT = 20
        private const val MEMBERS = 25
        private const val MAX_PATTERN = 500
        private const val GREP_NANOS = 3_000_000_000L

        private val json = Json { isLenient = true }

        private fun path() = LlmToolParam("path", "Path from the service root, as find_files returns it")
        private fun service() = LlmToolParam("service", "Another service of the project, by name; omit for this service", required = false)
    }
}
