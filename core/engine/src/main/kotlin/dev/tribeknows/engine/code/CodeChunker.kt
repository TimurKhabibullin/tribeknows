package dev.tribeknows.engine.code

import dev.tribeknows.engine.ingest.Chunker
import dev.tribeknows.engine.ingest.MarkdownParser
import dev.tribeknows.protocol.SymbolKind
import org.treesitter.TSLanguage
import org.treesitter.TSNode
import org.treesitter.TSParser
import org.treesitter.TreeSitterJava
import org.treesitter.TreeSitterKotlin

/** Фрагмент кода. Строки — с единицы, включительно. */
data class CodeChunk(
    val ordinal: Int,
    val text: String,
    val lineStart: Int,
    val lineEnd: Int,
    /** `OrderService` или `OrderService.create`; для файлов без грамматики — `null`. */
    val symbol: String?,
    val kind: SymbolKind,
    /** Контекст для поиска и эмбеддинга: класс, метод или раздел файла. */
    val headingPath: List<String>,
    /** Первая фраза комментария класса: метод без неё теряет смысл для поиска на естественном языке. */
    val context: String? = null,
)

/** Объявление типа — для анализа сервиса и подбора образцов. */
data class TypeInfo(
    val name: String,
    /** С пакетом, если он известен. */
    val qualifiedName: String,
    /** `class`, `interface`, `enum`, `record`, `object`, `data class`… */
    val keyword: String,
    val kind: SymbolKind,
    val annotations: List<String>,
    val lineStart: Int,
    val lineEnd: Int,
    /** Строки объявления до тела: аннотации, имя, наследование. */
    val signature: String,
    /** Сигнатуры методов и конструкторов. */
    val members: List<String>,
    val outer: String? = null,
)

data class ParsedCode(
    val packageName: String?,
    val imports: List<String>,
    val types: List<TypeInfo>,
    val chunks: List<CodeChunk>,
    /** Грамматика нашла ошибки разбора; такие места нарезаны по строкам. */
    val hasErrors: Boolean,
    /** Главный тип файла: тип первого класса или тип файла без грамматики. */
    val fileKind: SymbolKind,
)

/**
 * Нарезка кода по смысловым единицам (FR-4.1).
 *
 * Java и Kotlin разбираются tree-sitter: маленький класс — один фрагмент; большой — «шапка»
 * (аннотации, сигнатура, поля и сигнатуры методов) плюс по фрагменту на метод; длинный метод режется по строкам.
 * Конфигурация, сборка, SQL и прочее режутся по разделам. Ни один фрагмент не превышает предел модели эмбеддингов.
 *
 * @param countTokens счётчик токенов модели эмбеддингов
 * @param maxTokens предел модели на весь текст фрагмента вместе с префиксом
 */
class CodeChunker(
    private val countTokens: (String) -> Int,
    private val maxTokens: Int,
    private val targetTokens: Int = minOf(350, maxTokens),
) {
    fun chunk(file: CodeFile, text: String): ParsedCode = chunk(file.relative, file.lang, text)

    fun chunk(relative: String, lang: CodeLang, text: String): ParsedCode {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        return when (lang) {
            CodeLang.JAVA -> Syntax(relative, lines, JAVA).parse()
            CodeLang.KOTLIN -> Syntax(relative, lines, KOTLIN).parse()
            CodeLang.MARKDOWN -> markdown(relative, text)
            else -> sections(relative, lang, lines)
        }
    }

    /** Префикс фрагмента для эмбеддинга и полнотекстового поиска: путь и контекст. */
    fun prefix(relative: String, headingPath: List<String>): String =
        (listOf(relative) + headingPath).joinToString(" › ")

    private fun budget(relative: String, heading: List<String>): Int =
        (maxTokens - countTokens(prefix(relative, heading)) - 2).coerceAtLeast(32)

    /** Оценка без токенизатора: для кода токен модели e5 — в среднем около трёх символов. */
    private fun estimate(s: String): Int = s.length / 3 + 1

    // ---------- Разбивка по строкам ----------

    private inner class Emitter(private val relative: String, private val lines: List<String>) {
        val chunks = ArrayList<CodeChunk>()

        /** Строки [from..to] (с нуля) одним фрагментом или несколькими, если не помещаются в предел. */
        /** Комментарий текущего класса — добавляется к фрагментам его членов. */
        var context: String? = null

        fun range(from: Int, to: Int, symbol: String?, kind: SymbolKind, heading: List<String>) {
            var a = from
            var b = to
            while (a <= b && lines[a].isBlank()) a++
            while (b >= a && lines[b].isBlank()) b--
            if (a > b) return
            val limit = budget(relative, heading)
            for ((s, e) in split(a, b, limit)) {
                emit(lines.subList(s, e + 1).joinToString("\n"), s, e, symbol, kind, heading)
            }
        }

        fun emit(text: String, from: Int, to: Int, symbol: String?, kind: SymbolKind, heading: List<String>) {
            chunks += CodeChunk(chunks.size, text, from + 1, to + 1, symbol, kind, heading, context)
        }

        /** Делит диапазон строк на куски не длиннее предела, предпочитая пустые строки как границы. */
        private fun split(from: Int, to: Int, limit: Int): List<Pair<Int, Int>> {
            val whole = lines.subList(from, to + 1).joinToString("\n")
            if (estimate(whole) <= limit && countTokens(whole) <= limit) return listOf(from to to)
            val out = ArrayList<Pair<Int, Int>>()
            var start = from
            while (start <= to) {
                var end = start
                var size = estimate(lines[start])
                var lastBlank = -1
                while (end + 1 <= to && size + estimate(lines[end + 1]) <= limit) {
                    end++
                    size += estimate(lines[end]) + 1
                    if (lines[end].isBlank()) lastBlank = end
                }
                // Граница по пустой строке, если она не слишком близко к началу
                if (end < to && lastBlank > start + (end - start) / 2) end = lastBlank
                // Оценка могла ошибиться: проверяем токенизатором и при необходимости укорачиваем
                while (end > start && countTokens(lines.subList(start, end + 1).joinToString("\n")) > limit) {
                    end = start + (end - start) * 3 / 4
                }
                out += start to end
                start = end + 1
                while (start <= to && lines[start].isBlank()) start++
            }
            return out
        }
    }

    // ---------- Java и Kotlin ----------

    private class LangSpec(
        val language: () -> TSLanguage,
        val typeNodes: Set<String>,
        val bodyNodes: Set<String>,
        val memberNodes: Set<String>,
        val typeNames: Set<String>,
        val memberNames: Set<String>,
        val packageNode: String,
        val importNodes: Set<String>,
        val topLevelFunctions: Set<String>,
    )

    private inner class Syntax(private val relative: String, private val lines: List<String>, private val spec: LangSpec) {
        private val source = lines.joinToString("\n")
        private val bytes = source.toByteArray(Charsets.UTF_8)
        private val emitter = Emitter(relative, lines)
        private val types = ArrayList<TypeInfo>()
        private var packageName: String? = null

        fun parse(): ParsedCode {
            val root = parser(spec).parseString(null, source).rootNode
            val hasErrors = root.hasError()
            val imports = ArrayList<String>()
            val topTypes = ArrayList<TSNode>()
            val topFunctions = ArrayList<TSNode>()
            for (i in 0 until root.childCount) {
                val c = root.getChild(i)
                when (c.type) {
                    spec.packageNode -> packageName = text(c).removePrefix("package").trim().trimEnd(';').trim()
                    in spec.importNodes -> collectImports(c, imports)
                    in spec.typeNodes -> topTypes += c
                    in spec.topLevelFunctions -> topFunctions += c
                }
            }
            val covered = BooleanArray(lines.size)
            fun cover(from: Int, to: Int) {
                for (r in from..minOf(to, lines.lastIndex)) covered[r] = true
            }

            val whole = lines.joinToString("\n")
            val fileSmall = estimate(whole) <= targetTokens && countTokens(whole) <= targetTokens
            topTypes.forEach { describe(it, emptyList(), null) }
            val mainKind = types.firstOrNull()?.kind ?: if (topFunctions.isNotEmpty()) SymbolKind.FUNCTION else fallbackKind()

            if (fileSmall) {
                // Маленький файл целиком: так модель видит импорты и все объявления вместе
                val main = types.firstOrNull()
                emitter.range(0, lines.lastIndex, main?.name ?: fileName(), mainKind, listOfNotNull(main?.name))
            } else {
                for (t in topTypes) {
                    val (from, to) = extendedRange(t)
                    cover(from, to)
                    emitType(t, emptyList())
                }
                for (f in topFunctions) {
                    val (from, to) = extendedRange(f)
                    cover(from, to)
                    val name = nameOf(f, spec.memberNames) ?: "?"
                    emitter.range(from, to, name, SymbolKind.FUNCTION, listOf(signatureLine(f)))
                }
                // Остальное (свойства верхнего уровня, места с ошибками разбора, например `fun interface`) — по строкам
                leftovers(covered, mainKind)
            }
            return ParsedCode(packageName, imports, types, emitter.chunks, hasErrors, mainKind)
        }

        private fun fileName() = relative.substringAfterLast('/')

        private fun fallbackKind(): SymbolKind = if (isTestPath(relative)) SymbolKind.TEST else SymbolKind.OTHER

        private fun leftovers(covered: BooleanArray, kind: SymbolKind) {
            var r = 0
            while (r < lines.size) {
                if (covered[r] || isNoise(lines[r])) {
                    r++
                    continue
                }
                val start = r
                while (r < lines.size && !covered[r]) r++
                val end = r - 1
                val region = lines.subList(start, end + 1)
                if (region.all { isNoise(it) }) continue
                val name = region.firstNotNullOfOrNull { DECL.find(it)?.groupValues?.get(2) }
                emitter.range(start, end, name ?: fileName(), if (name != null) kind else SymbolKind.OTHER, listOfNotNull(name))
            }
        }

        private fun isNoise(line: String): Boolean {
            val t = line.trim()
            return t.isEmpty() || t.startsWith("package ") || t.startsWith("import ") || t == "}" || t == "{"
        }

        /** Сведения о типе и вложенных типах — без нарезки. */
        private fun describe(node: TSNode, outer: List<String>, outerName: String?): TypeInfo {
            val name = nameOf(node, spec.typeNames) ?: if (node.type == "companion_object") "Companion" else "?"
            val (from, _) = extendedRange(node)
            val body = bodyOf(node)
            val sigEnd = body?.startPoint?.row ?: node.endPoint.row
            val header = lines.subList(from, minOf(sigEnd, from + 20) + 1).joinToString("\n")
            val annotations = ANNOTATION.findAll(header).map { it.groupValues[1] }.distinct().toList()
            val keyword = keywordOf(node)
            val kind = classify(name, annotations, header, relative, keyword)
            val members = membersOf(node)
            val qualified = listOfNotNull(packageName?.takeIf { it.isNotEmpty() }).plus(outer).plus(name).joinToString(".")
            val info = TypeInfo(
                name = name,
                qualifiedName = qualified,
                keyword = keyword,
                kind = kind,
                annotations = annotations,
                lineStart = from + 1,
                lineEnd = node.endPoint.row + 1,
                signature = header.trim(),
                members = members.filter { it.type in spec.memberNodes }.map { signatureLine(it) },
                outer = outerName,
            )
            types += info
            members.filter { it.type in spec.typeNodes }.forEach { describe(it, outer + name, name) }
            return info
        }

        /** Первая фраза KDoc или Javadoc над объявлением. */
        private fun docOf(node: TSNode): String? {
            val (from, _) = extendedRange(node)
            val text = lines.subList(from, node.startPoint.row).map { it.trim() }
                .filter { it.startsWith("/**") || it.startsWith("*") || it.startsWith("//") }
                .joinToString(" ") { it.removePrefix("/**").removePrefix("*/").removePrefix("*").removePrefix("//").removeSuffix("*/").trim() }
                .replace(Regex("\\s+"), " ").trim()
            if (text.isEmpty()) return null
            val sentence = Regex("^(.{20,}?[.!?])(\\s|$)").find(text)?.groupValues?.get(1) ?: text
            return sentence.take(200)
        }

        private fun emitType(node: TSNode, outer: List<String>) {
            val outerContext = emitter.context
            emitter.context = docOf(node) ?: outerContext
            try {
                emitTypeBody(node, outer)
            } finally {
                emitter.context = outerContext
            }
        }

        private fun emitTypeBody(node: TSNode, outer: List<String>) {
            val name = nameOf(node, spec.typeNames) ?: if (node.type == "companion_object") "Companion" else "?"
            val path = outer + name
            val info = types.firstOrNull { it.lineStart - 1 == extendedRange(node).first && it.name == name }
            val kind = info?.kind ?: SymbolKind.CLASS
            val (from, to) = extendedRange(node)
            val members = membersOf(node)
            val text = lines.subList(from, to + 1).joinToString("\n")
            val small = estimate(text) <= targetTokens && countTokens(text) <= targetTokens
            if (small || members.isEmpty()) {
                emitter.range(from, to, path.joinToString("."), kind, path)
                return
            }
            // «Шапка»: всё, кроме тел методов и вложенных типов, — сигнатуры остаются
            val hidden = BooleanArray(lines.size)
            val summary = HashMap<Int, String>()
            for (m in members) {
                val (mFrom, mTo) = extendedRange(m)
                val sigTo = signatureEndRow(m)
                for (r in mFrom..mTo) if (r > sigTo) hidden[r] = true
                if (mTo > sigTo) summary[sigTo] = lines[sigTo].trimEnd().let { if (it.endsWith("{")) "$it … }" else "$it …" }
            }
            val headerText = (from..to).filter { !hidden[it] }.joinToString("\n") { summary[it] ?: lines[it] }
            val limit = budget(relative, path)
            if (countTokens(headerText) <= limit) {
                emitter.emit(headerText, from, to, path.joinToString("."), kind, path)
            } else {
                // Очень большой класс: шапка обрезается, тела методов всё равно попадут отдельными фрагментами
                val cut = headerText.lines().fold(StringBuilder()) { sb, l ->
                    if (estimate(sb.toString() + l) < limit) sb.append(l).append('\n') else sb
                }.toString().trimEnd()
                emitter.emit(cut, from, to, path.joinToString("."), kind, path)
            }
            for (m in members) {
                if (m.type in spec.typeNodes) {
                    emitType(m, path)
                } else {
                    val (mFrom, mTo) = extendedRange(m)
                    val memberName = memberName(m)
                    emitter.range(mFrom, mTo, (path + memberName).joinToString("."), kind, path + signatureLine(m))
                }
            }
        }

        private fun memberName(m: TSNode): String = when (m.type) {
            "secondary_constructor" -> "constructor"
            "compact_constructor_declaration" -> "constructor"
            else -> nameOf(m, spec.memberNames) ?: "?"
        }

        /** Члены тела типа: методы, конструкторы и вложенные типы. Поля остаются в шапке. */
        private fun membersOf(node: TSNode): List<TSNode> {
            val body = bodyOf(node) ?: return emptyList()
            val out = ArrayList<TSNode>()
            fun collect(n: TSNode) {
                for (i in 0 until n.childCount) {
                    val c = n.getChild(i)
                    when (c.type) {
                        in spec.memberNodes, in spec.typeNodes -> out += c
                        in spec.bodyNodes -> collect(c)
                    }
                }
            }
            collect(body)
            return out
        }

        private fun bodyOf(node: TSNode): TSNode? {
            for (i in 0 until node.childCount) {
                val c = node.getChild(i)
                if (c.type in spec.bodyNodes) return c
            }
            return null
        }

        /** Последняя строка сигнатуры члена: перед телом или до `=` выражения. */
        private fun signatureEndRow(m: TSNode): Int {
            for (i in 0 until m.childCount) {
                val c = m.getChild(i)
                if (c.type == "block" || c.type == "function_body" || c.type == "constructor_body" || c.type in spec.bodyNodes) {
                    return c.startPoint.row
                }
            }
            return m.startPoint.row
        }

        /** Сигнатура одной строкой: без аннотаций и тела. */
        private fun signatureLine(m: TSNode): String {
            val from = m.startPoint.row
            val to = signatureEndRow(m)
            return lines.subList(from, to + 1)
                .map { it.trim() }
                .filter { !it.startsWith("@") && !it.startsWith("//") && !it.startsWith("*") && !it.startsWith("/*") }
                .joinToString(" ")
                .substringBefore("{")
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifEmpty { lines[from].trim() }
                .take(160)
        }

        /** Строки объявления вместе с комментариями и аннотациями над ним. */
        private fun extendedRange(node: TSNode): Pair<Int, Int> {
            var from = node.startPoint.row
            while (from > 0) {
                val t = lines[from - 1].trim()
                val attached = t.startsWith("@") || t.startsWith("//") || t.startsWith("/*") || t.startsWith("*") || t.endsWith("*/")
                if (!attached) break
                from--
            }
            return from to node.endPoint.row
        }

        private fun keywordOf(node: TSNode): String {
            val first = lines[node.startPoint.row]
            val m = KEYWORD.find(text(node).substringBefore('{').substringBefore('('))
                ?: KEYWORD.find(first)
            return when (node.type) {
                "companion_object" -> "companion object"
                "object_declaration" -> "object"
                "record_declaration" -> "record"
                "enum_declaration" -> "enum"
                "interface_declaration" -> "interface"
                "annotation_type_declaration" -> "@interface"
                else -> m?.value?.trim()?.replace(Regex("\\s+"), " ") ?: "class"
            }
        }

        private fun nameOf(node: TSNode, nameTypes: Set<String>): String? {
            for (i in 0 until node.childCount) {
                val c = node.getChild(i)
                if (c.type in nameTypes) return text(c)
            }
            return null
        }

        private fun collectImports(node: TSNode, out: MutableList<String>) {
            if (node.type == "import_declaration" || node.type == "import_header") {
                out += text(node).removePrefix("import").trim().trimEnd(';').removePrefix("static ").trim()
                return
            }
            for (i in 0 until node.childCount) collectImports(node.getChild(i), out)
        }

        private fun text(node: TSNode): String = String(bytes, node.startByte, node.endByte - node.startByte, Charsets.UTF_8)
    }

    // ---------- Файлы без грамматики ----------

    private fun markdown(relative: String, text: String): ParsedCode {
        val doc = MarkdownParser.parse(text)
        val title = doc.title?.takeIf { it.isNotBlank() } ?: relative.substringAfterLast('/')
        val chunks = Chunker(countTokens, maxTokens - countTokens(relative) - 2).chunk(doc, title).mapIndexed { i, c ->
            CodeChunk(i, c.text, c.lineStart ?: 1, c.lineEnd ?: c.lineStart ?: 1, null, SymbolKind.DOC, c.headingPath)
        }
        return ParsedCode(null, emptyList(), emptyList(), chunks, false, SymbolKind.DOC)
    }

    /** Разделы файла: ключи верхнего уровня YAML, группы свойств, SQL-операторы, абзацы — и упаковка в фрагменты. */
    private fun sections(relative: String, lang: CodeLang, lines: List<String>): ParsedCode {
        val kind = fileKind(relative, lang)
        val starts = ArrayList<Pair<Int, String?>>()
        var prevGroup: String? = null
        var statementEnded = false
        for ((i, line) in lines.withIndex()) {
            val t = line.trim()
            when (lang) {
                CodeLang.YAML -> {
                    if (t == "---") starts += i to null
                    else if (line.isNotEmpty() && !line[0].isWhitespace() && !t.startsWith("#") && !t.startsWith("-") && t.contains(':')) {
                        starts += i to t.substringBefore(':').trim('"', '\'')
                    }
                }
                CodeLang.PROPERTIES -> {
                    if (t.isEmpty() || t.startsWith("#") || t.startsWith("!")) continue
                    val group = t.substringBefore('=').substringBefore(':').substringBefore('.').trim()
                    if (group != prevGroup) starts += i to group
                    prevGroup = group
                }
                CodeLang.SQL -> {
                    // Новый оператор — первая непустая строка после `;`
                    if (t.isNotEmpty() && !t.startsWith("--") && (i == 0 || statementEnded)) {
                        starts += i to SQL_HEAD.find(t)?.value?.trim()
                        statementEnded = false
                    }
                    if (t.endsWith(";")) statementEnded = true
                }
                CodeLang.TOML -> if (t.startsWith("[")) starts += i to t.trim('[', ']')
                else -> if (t.isNotEmpty() && (i == 0 || lines[i - 1].isBlank()) && !line[0].isWhitespace()) starts += i to null
            }
        }
        if (starts.isEmpty() || starts.first().first != 0) starts.add(0, 0 to null)

        val emitter = Emitter(relative, lines)
        val ranges = starts.mapIndexed { idx, (s, name) -> Triple(s, (starts.getOrNull(idx + 1)?.first ?: lines.size) - 1, name) }
        // Мелкие разделы объединяются до целевого размера
        var groupFrom = -1
        var groupTo = -1
        val names = ArrayList<String>()
        fun flush() {
            if (groupFrom < 0) return
            emitter.range(groupFrom, groupTo, null, kind, names.take(3))
            groupFrom = -1
            names.clear()
        }
        for ((s, e, name) in ranges) {
            if (s > e) continue
            if (groupFrom >= 0 && estimate(lines.subList(groupFrom, e + 1).joinToString("\n")) > targetTokens) flush()
            if (groupFrom < 0) groupFrom = s
            groupTo = e
            if (name != null) names += name
        }
        flush()
        return ParsedCode(null, emptyList(), emptyList(), emitter.chunks, false, kind)
    }

    companion object {
        private val ANNOTATION = Regex("@([A-Z][A-Za-z0-9_]*)")
        private val KEYWORD = Regex(
            "\\b((?:(?:data|sealed|abstract|open|enum|annotation|value|inner|fun|final|static|public|private|protected|internal)\\s+)*" +
                "(?:class|interface|object|record|enum))\\b",
        )
        private val DECL = Regex("\\b(class|interface|object|fun|record|enum)\\s+([A-Za-z_][A-Za-z0-9_]*)")
        private val SQL_HEAD = Regex("^(?i)(create|alter|drop|insert|update|delete)\\s+\\w+(\\s+(if\\s+not\\s+exists\\s+)?[\\w.\"`]+)?")

        private val JAVA = LangSpec(
            language = { TreeSitterJava() },
            typeNodes = setOf("class_declaration", "interface_declaration", "enum_declaration", "record_declaration", "annotation_type_declaration"),
            bodyNodes = setOf("class_body", "interface_body", "enum_body", "enum_body_declarations", "annotation_type_body"),
            memberNodes = setOf("method_declaration", "constructor_declaration", "compact_constructor_declaration"),
            typeNames = setOf("identifier"),
            memberNames = setOf("identifier"),
            packageNode = "package_declaration",
            importNodes = setOf("import_declaration"),
            topLevelFunctions = emptySet(),
        )

        private val KOTLIN = LangSpec(
            language = { TreeSitterKotlin() },
            typeNodes = setOf("class_declaration", "object_declaration", "companion_object"),
            bodyNodes = setOf("class_body", "enum_class_body"),
            memberNodes = setOf("function_declaration", "secondary_constructor"),
            typeNames = setOf("type_identifier", "simple_identifier"),
            memberNames = setOf("simple_identifier"),
            packageNode = "package_header",
            importNodes = setOf("import_list", "import_header"),
            topLevelFunctions = setOf("function_declaration"),
        )

        /** Парсер tree-sitter не потокобезопасен: по одному на поток и язык. */
        private val parsers = ThreadLocal.withInitial { HashMap<LangSpec, TSParser>() }

        private fun parser(spec: LangSpec): TSParser = parsers.get().getOrPut(spec) {
            TSParser().apply { setLanguage(spec.language()) }
        }

        fun isTestPath(relative: String): Boolean {
            val p = "/$relative"
            return p.contains("/src/test/") || p.contains("/src/it/") || p.contains("/src/integrationTest/") ||
                p.contains("/src/testFixtures/") || p.contains("/test/java/") || p.contains("/test/kotlin/")
        }

        /** Тип символа по аннотациям, наследованию, имени и расположению. */
        fun classify(name: String, annotations: List<String>, header: String, relative: String, keyword: String): SymbolKind {
            val a = annotations.toSet()
            fun nameEnds(vararg s: String) = s.any { name.endsWith(it) }
            return when {
                isTestPath(relative) || nameEnds("Test", "Tests", "IT", "Spec") && (isTestPath(relative) || "Test" in a) -> SymbolKind.TEST
                "SpringBootApplication" in a -> SymbolKind.APPLICATION
                "ControllerAdvice" in a || "RestControllerAdvice" in a -> SymbolKind.ERROR_HANDLER
                "RestController" in a || "Controller" in a || ("Path" in a && nameEnds("Resource", "Controller")) -> SymbolKind.CONTROLLER
                "FeignClient" in a || "HttpExchange" in a || (keyword.contains("interface") && nameEnds("Client")) -> SymbolKind.CLIENT
                "Entity" in a || "Table" in a || "Document" in a || "MappedSuperclass" in a || "Embeddable" in a -> SymbolKind.ENTITY
                "Repository" in a || REPOSITORY_BASES.containsMatchIn(header) || nameEnds("Repository", "Dao") -> SymbolKind.REPOSITORY
                "Mapper" in a || nameEnds("Mapper", "Converter") -> SymbolKind.MAPPER
                "Configuration" in a || "ConfigurationProperties" in a || "AutoConfiguration" in a || a.any { it.startsWith("Enable") } ||
                    nameEnds("Config", "Configuration", "Properties") -> SymbolKind.CONFIGURATION
                "KafkaListener" in a || "RabbitListener" in a || "JmsListener" in a || nameEnds("Listener", "Consumer") -> SymbolKind.LISTENER
                "Service" in a || nameEnds("Service", "ServiceImpl", "UseCase", "Facade") -> SymbolKind.SERVICE
                nameEnds("Exception", "Error") && EXCEPTION_BASES.containsMatchIn(header) -> SymbolKind.EXCEPTION
                nameEnds("Dto", "DTO", "Request", "Response", "Command", "Payload") -> SymbolKind.DTO
                else -> SymbolKind.CLASS
            }
        }

        private val REPOSITORY_BASES = Regex("\\b(Jpa|Crud|Mongo|PagingAndSorting|Reactive|Coroutine|ReactiveCrud|CoroutineCrud|ListCrud|R2dbc)?Repository<|JpaSpecificationExecutor")
        private val EXCEPTION_BASES = Regex("Exception|Throwable|Error\\b")

        /** Тип файла без грамматики. */
        fun fileKind(relative: String, lang: CodeLang): SymbolKind {
            val name = relative.substringAfterLast('/')
            val lower = relative.lowercase()
            return when {
                lang == CodeLang.MARKDOWN -> SymbolKind.DOC
                name in BUILD_FILES || name.endsWith(".versions.toml") || lang == CodeLang.GRADLE -> SymbolKind.BUILD
                lower.contains("db/migration") || lower.contains("db/changelog") || lower.contains("liquibase") ||
                    (lang == CodeLang.SQL && (name.startsWith("schema") || lower.contains("/db/"))) ||
                    Regex("^[VRU]\\d+.*__.*\\.sql$").matches(name) -> SymbolKind.MIGRATION
                isTestPath(relative) -> SymbolKind.TEST
                lang == CodeLang.YAML || lang == CodeLang.PROPERTIES || name.startsWith("logback") -> SymbolKind.CONFIG
                else -> SymbolKind.OTHER
            }
        }

        private val BUILD_FILES = setOf("pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts", "gradle.properties")
    }
}
