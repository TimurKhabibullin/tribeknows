package dev.tribeknows.engine.generate

import dev.tribeknows.engine.analysis.ServiceScan
import dev.tribeknows.engine.code.CodeChunker
import dev.tribeknows.engine.code.CodeFiles
import dev.tribeknows.engine.code.CodeLang
import dev.tribeknows.engine.code.ParsedCode
import dev.tribeknows.engine.code.TypeInfo

/**
 * Конструкторы и методы Java-классов сервиса — чтобы до показа пользователю найти в сгенерированном коде
 * вызовы того, чего нет (`Owner.setId`, `new PetType("dog")`, `OwnerDetails.builder()`), и дать модели настоящий API.
 *
 * Проверяются только типы, о которых известно всё: Java без Lombok, предки — тоже классы сервиса.
 * Если среди предков внешний класс (`JpaRepository`) или в файле есть Lombok, методы могут быть сгенерированы
 * или унаследованы — такой тип считается открытым и не проверяется.
 */
internal class ProjectApi {
    /** [text] — объявление без модификаторов (`void setName(String name)`), [call] — как вызывать (`setName(String name)`). */
    class Member(val name: String, val text: String, val arity: Int?, val varargs: Boolean, val isStatic: Boolean, val call: String = text) {
        fun accepts(n: Int) = arity == null || n == arity || (varargs && n >= arity - 1)
    }

    class Type(
        val name: String,
        val fqn: String,
        val keyword: String,
        val pkg: String?,
        val imports: List<String>,
        val supers: List<String>,
        /** Lombok, Kotlin и т. п.: члены известны не полностью. */
        val opaque: Boolean,
        val constructors: List<Member>,
        val methods: List<Member>,
        val nested: MutableList<Type> = ArrayList(),
    )

    private val byFqn = HashMap<String, Type>()
    private val bySimple = HashMap<String, MutableList<Type>>()
    private val chunker by lazy { CodeChunker({ it.length / 3 + 1 }, maxTokens = 512) }

    fun add(parsed: ParsedCode, lang: CodeLang) {
        val lombok = parsed.imports.any { it.removePrefix("static ").startsWith("lombok") }
        val opaque = lang != CodeLang.JAVA || lombok
        for (t in parsed.types) {
            val type = toType(t, parsed, opaque)
            byFqn[type.fqn] = type
            if (t.outer == null) bySimple.getOrPut(type.name) { ArrayList() } += type
        }
        for (t in parsed.types) {
            val owner = byFqn[t.qualifiedName.substringBeforeLast('.')] ?: continue
            byFqn[t.qualifiedName]?.let { if (it !in owner.nested) owner.nested += it }
        }
    }

    fun addGenerated(path: String, code: String) {
        val lang = CodeFiles.langOf(path.substringAfterLast('/')) ?: return
        if (lang != CodeLang.JAVA && lang != CodeLang.KOTLIN) return
        runCatching { chunker.chunk(path, lang, code) }.getOrNull()?.let { add(it, lang) }
    }

    // ---------- Проверка ----------

    /** Вызовы несуществующих конструкторов и методов классов сервиса в Java-файле. */
    fun check(path: String, code: String): List<String> {
        if (CodeFiles.langOf(path.substringAfterLast('/')) != CodeLang.JAVA) return emptyList()
        val text = blank(code)
        val pkg = PACKAGE.find(code)?.groupValues?.get(1)
        val imports = IMPORT.findAll(code).filter { it.groupValues[1].isBlank() }.map { it.groupValues[2] }.toList()
        fun resolve(name: String): Type? = resolveQualified(name, imports, pkg)
        val problems = LinkedHashSet<String>()
        fun line(offset: Int) = text.substring(0, offset).count { it == '\n' } + 1

        // new Type(...)
        for (m in NEW.findAll(text)) {
            val type = resolve(m.groupValues[1]) ?: continue
            val open = m.range.last
            val close = closing(text, open) ?: continue
            if (text.substring(close + 1).trimStart().startsWith("{")) continue // анонимный класс
            if (type.opaque || type.keyword != "class" && type.keyword != "record") continue
            val n = countArgs(text, open, close)
            val ctors = constructorsOf(type)
            if (ctors.none { it.accepts(n) }) {
                problems += "строка ${line(m.range.first)}: у `${type.name}` нет конструктора с ${args(n)}. Есть: ${ctors.joinToString(", ") { "`${it.text}`" }}"
            }
        }
        // Type.method(...) и Outer.Inner.method(...)
        for (m in STATIC_CALL.findAll(text)) {
            val type = resolve(m.groupValues[1]) ?: continue
            val methods = methodsOf(type) ?: continue
            val name = m.groupValues[2]
            val found = methods.filter { it.name == name }
            if (found.isEmpty()) {
                val statics = staticsOf(type)
                problems += "строка ${line(m.range.first)}: у `${type.name}` нет метода `$name`." +
                    if (statics.isNotEmpty()) " Статические методы: ${statics.joinToString(", ") { "`$it`" }}" else " Статических методов нет"
                continue
            }
            val close = closing(text, m.range.last) ?: continue
            val n = countArgs(text, m.range.last, close)
            if (found.none { it.accepts(n) }) problems += arityProblem(line(m.range.first), type, name, n, found)
        }
        // variable.method(...)
        val vars = variables(text, ::resolve)
        for (m in VAR_CALL.findAll(text)) {
            val type = vars[m.groupValues[1]] ?: continue
            val methods = methodsOf(type) ?: continue
            val name = m.groupValues[2]
            val found = methods.filter { it.name == name }
            if (found.isEmpty()) {
                problems += "строка ${line(m.range.first)}: у `${type.name}` нет метода `$name`. Есть: " +
                    methods.filter { !it.isStatic && it.name !in OBJECT_METHODS }.map { it.text }.distinct().take(20).joinToString(", ") { "`$it`" }
                continue
            }
            val close = closing(text, m.range.last) ?: continue
            val n = countArgs(text, m.range.last, close)
            if (found.none { it.accepts(n) }) problems += arityProblem(line(m.range.first), type, name, n, found)
        }
        return problems.take(15)
    }

    private fun arityProblem(line: Int, type: Type, name: String, n: Int, found: List<Member>) =
        "строка $line: `${type.name}.$name` не принимает ${args(n)}. Есть: ${found.joinToString(", ") { "`${it.text}`" }}"

    private fun args(n: Int) = when (n) {
        0 -> "0 аргументов"
        1 -> "1 аргументом"
        else -> "$n аргументами"
    }

    /** Переменные и поля с типом класса сервиса; имя с разными типами в разных местах не используется. */
    private fun variables(text: String, resolve: (String) -> Type?): Map<String, Type> {
        val seen = HashMap<String, Type?>()
        for (m in DECLARATION.findAll(text)) {
            val name = m.groupValues[2]
            if (name in KEYWORDS) continue
            val type = resolve(m.groupValues[1])
            if (name in seen && seen[name] != type) seen[name] = null else if (name !in seen) seen[name] = type
        }
        for (m in VAR_NEW.findAll(text)) {
            val name = m.groupValues[1]
            val type = resolve(m.groupValues[2])
            if (name in seen && seen[name] != type) seen[name] = null else if (name !in seen) seen[name] = type
        }
        return seen.mapNotNull { (k, v) -> v?.let { k to it } }.toMap()
    }

    // ---------- Модель типов ----------

    private fun resolveQualified(name: String, imports: List<String>, pkg: String?): Type? {
        val parts = name.split('.')
        var type = resolveSimple(parts.first(), imports, pkg) ?: return null
        for (p in parts.drop(1)) type = type.nested.firstOrNull { it.name == p } ?: return null
        return type
    }

    private fun resolveSimple(simple: String, imports: List<String>, pkg: String?): Type? {
        imports.firstOrNull { it.substringAfterLast('.') == simple }?.let { return byFqn[it] }
        val candidates = bySimple[simple] ?: return null
        candidates.firstOrNull { it.pkg == pkg }?.let { return it }
        imports.filter { it.endsWith(".*") }.forEach { w -> candidates.firstOrNull { it.pkg == w.removeSuffix(".*") }?.let { return it } }
        return candidates.singleOrNull()
    }

    private fun constructorsOf(t: Type): List<Member> = t.constructors.ifEmpty { listOf(Member(t.name, "${t.name}()", 0, false, false)) }

    /** Все методы типа с унаследованными; `null`, если состав неизвестен. */
    private fun methodsOf(t: Type, depth: Int = 0): List<Member>? {
        if (t.opaque || depth > 8) return null
        val out = ArrayList(t.methods)
        for (s in t.supers) {
            val parent = resolveSimple(s.substringAfterLast('.'), t.imports, t.pkg) ?: return null
            out += methodsOf(parent, depth + 1) ?: return null
        }
        out += OBJECT_METHODS.map { Member(it, "$it()", null, false, false) }
        return out
    }

    private fun staticsOf(t: Type, prefix: String = t.name): List<String> =
        t.methods.filter { it.isStatic }.map { "$prefix.${it.call}" } +
            t.nested.flatMap { staticsOf(it, "$prefix.${it.name}") }

    private fun toType(t: TypeInfo, parsed: ParsedCode, opaque: Boolean): Type {
        val sig = stripAnnotations(t.signature).replace(Regex("\\s+"), " ")
        val ctors = ArrayList<Member>()
        val methods = ArrayList<Member>()
        for (raw in t.members) {
            val m = member(raw) ?: continue
            if (m.name == t.name) ctors += m else methods += m
        }
        val keyword = KIND.findAll(t.keyword).lastOrNull()?.value ?: t.keyword
        when (keyword) {
            "record" -> {
                val head = sig.substringAfter("record ${t.name}")
                val open = head.indexOf('(')
                val close = if (open >= 0) closing(head, open) else null
                if (open >= 0 && close != null) {
                    val comps = splitTop(head.substring(open + 1, close))
                    if (ctors.none { it.arity == comps.size }) ctors += Member(t.name, "${t.name}(${comps.joinToString(", ")})", comps.size, false, false)
                    comps.forEach { c ->
                        val name = c.trim().substringAfterLast(' ')
                        if (methods.none { it.name == name && it.arity == 0 }) methods += Member(name, "${c.trim().substringBeforeLast(' ')} $name()", 0, false, false)
                    }
                }
            }
            "enum" -> {
                methods += Member("values", "${t.name}[] values()", 0, false, true, "values()")
                methods += Member("valueOf", "${t.name} valueOf(String name)", 1, false, true, "valueOf(String name)")
                methods += Member("name", "String name()", 0, false, false, "name()")
                methods += Member("ordinal", "int ordinal()", 0, false, false, "ordinal()")
                methods += Member("compareTo", "int compareTo(${t.name} o)", 1, false, false)
            }
        }
        // Наследование: `extends A` у класса, `extends A, B` у интерфейса, `implements …`; у enum и record — только интерфейсы
        val afterName = sig.substringAfter(" ${t.name}", "")
        val generic = removeGenerics(afterName.substringBefore("{"))
        val supers = SUPERS.findAll(generic).flatMap { it.groupValues[2].split(',') }.map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val abstract = Regex("\\babstract\\b").containsMatchIn(sig.substringBefore(t.name))
        return Type(
            name = t.name,
            fqn = t.qualifiedName,
            keyword = if (abstract) "abstract class" else keyword,
            pkg = parsed.packageName,
            imports = parsed.imports.filter { !it.startsWith("static ") },
            supers = supers,
            opaque = opaque,
            constructors = ctors,
            methods = methods,
        )
    }

    private fun member(raw: String): Member? {
        val s = stripAnnotations(raw).trim()
        val m = NAME_PAREN.find(s) ?: return null
        val name = m.groupValues[1]
        val open = m.range.last
        val close = closing(s, open)
        val params = close?.let { splitTop(s.substring(open + 1, it)) }
        val prefix = s.substring(0, m.range.first)
        val call = name + "(" + (params?.joinToString(", ") ?: "…") + ")"
        val text = (removeModifiers(prefix).replace(Regex("\\bstatic\\s+"), "") + call).trim()
        return Member(name, text, params?.size, params?.lastOrNull()?.contains("...") == true, Regex("\\bstatic\\b").containsMatchIn(prefix), call)
    }

    // ---------- Описание для модели ----------

    /** Настоящий API типов сервиса, упомянутых в тексте ошибок, — для круга «Исправить». */
    fun describeMentioned(problems: List<String>, code: String, limit: Int = 6): String {
        val pkg = PACKAGE.find(code)?.groupValues?.get(1)
        val imports = IMPORT.findAll(code).filter { it.groupValues[1].isBlank() }.map { it.groupValues[2] }.toList()
        val found = LinkedHashSet<Type>()
        for (p in problems) {
            FQN.findAll(p).forEach { m -> byFqn[m.value]?.let { found += it } }
            TYPE_WORD.findAll(p).forEach { m -> resolveQualified(m.value, imports, pkg)?.let { found += it } }
        }
        return found.filter { !it.opaque }.take(limit).joinToString("\n") { describe(it) }
    }

    fun describe(t: Type): String = buildString {
        append("`").append(t.name).append("` (").append(t.keyword).append(' ').append(t.fqn).appendLine(")")
        if (t.keyword == "class" || t.keyword == "record") {
            append("  конструкторы: ").appendLine(constructorsOf(t).joinToString(", ") { it.text })
        }
        val own = t.methods.map { (if (it.isStatic) "static " else "") + it.text }
        append("  методы: ").appendLine(own.ifEmpty { listOf("нет") }.joinToString(", "))
        if (t.supers.isNotEmpty()) {
            val inherited = methodsOf(t)?.filter { it !in t.methods && it.name !in OBJECT_METHODS }?.map { it.text }?.distinct()
            append("  наследует ").append(t.supers.joinToString(", "))
            if (!inherited.isNullOrEmpty()) append(": ").append(inherited.joinToString(", "))
            appendLine()
        }
        t.nested.forEach { n ->
            append("  вложенный `").append(t.name).append('.').append(n.name).append("`: ")
            appendLine((constructorsOf(n).takeIf { n.keyword == "class" }.orEmpty().map { it.text } + n.methods.map { (if (it.isStatic) "static " else "") + it.text }).joinToString(", "))
        }
    }

    companion object {
        fun of(scan: ServiceScan): ProjectApi = ProjectApi().apply {
            scan.code.forEach { f -> add(f.parsed, f.file.lang) }
        }

        private val PACKAGE = Regex("(?m)^\\s*package\\s+([\\w.]+)")
        private val IMPORT = Regex("(?m)^\\s*import\\s+(static\\s+)?([\\w.]+(?:\\.\\*)?)\\s*;?")
        private val NEW = Regex("\\bnew\\s+([A-Z]\\w*(?:\\.[A-Z]\\w*)*)\\s*(?:<[^<>()]*>)?\\s*\\(")
        private val STATIC_CALL = Regex("(?<![\\w.])([A-Z]\\w*(?:\\.[A-Z]\\w*)*)\\.([a-z]\\w*)\\s*\\(")
        private val VAR_CALL = Regex("(?<![\\w.])(?:this\\.)?([a-z]\\w*)\\.([a-zA-Z_]\\w*)\\s*\\(")
        private val DECLARATION = Regex("(?<![\\w.])([A-Z]\\w*(?:\\.[A-Z]\\w*)*)(?:<[^<>;=(){}]*(?:<[^<>]*>)?[^<>;=(){}]*>)?\\s+([a-z]\\w*)\\s*(?=[=;,):])")
        private val VAR_NEW = Regex("\\bvar\\s+([a-z]\\w*)\\s*=\\s*new\\s+([A-Z]\\w*(?:\\.[A-Z]\\w*)*)\\s*(?:<[^<>()]*>)?\\s*\\(")
        private val KIND = Regex("\\b(class|interface|enum|record)\\b")
        private val NAME_PAREN = Regex("([A-Za-z_]\\w*)\\s*\\(")
        private val SUPERS = Regex("\\b(extends|implements)\\s+([\\w.,\\s]+?)(?=\\bimplements\\b|\\bpermits\\b|$)")
        private val FQN = Regex("\\b(?:[a-z]\\w*\\.)+[A-Z]\\w*(?:\\.[A-Z]\\w*)*")
        private val TYPE_WORD = Regex("(?<![\\w.])[A-Z]\\w*(?:\\.[A-Z]\\w*)*")
        private val OBJECT_METHODS = setOf("equals", "hashCode", "toString", "getClass", "wait", "notify", "notifyAll")
        private val KEYWORDS = setOf("return", "new", "throw", "case", "else", "instanceof", "class", "extends", "implements")
        private val MODIFIERS = Regex("\\b(public|protected|private|final|abstract|synchronized|native|default|transient|volatile|strictfp)\\s+")

        private fun removeModifiers(s: String) = s.replace(MODIFIERS, "").replace(Regex("\\s+"), " ").trimStart()

        private fun stripAnnotations(s: String): String {
            var out = s
            while (true) {
                val m = Regex("@[\\w.]+").find(out) ?: return out
                var end = m.range.last + 1
                val rest = out.substring(end)
                if (rest.trimStart().startsWith("(")) {
                    val open = end + rest.indexOf('(')
                    end = (closing(out, open) ?: (out.length - 1)) + 1
                }
                out = out.removeRange(m.range.first, end)
            }
        }

        private fun removeGenerics(s: String): String {
            var out = s
            while (true) {
                val next = out.replace(Regex("<[^<>]*>"), "")
                if (next == out) return out
                out = next
            }
        }

        /** Индекс парной закрывающей скобки для `(` в позиции [open]. */
        fun closing(s: String, open: Int): Int? {
            var depth = 0
            for (i in open until s.length) {
                when (s[i]) {
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> { depth--; if (depth == 0) return i }
                }
            }
            return null
        }

        private fun splitTop(s: String): List<String> {
            if (s.isBlank()) return emptyList()
            val parts = ArrayList<String>()
            var depth = 0
            var start = 0
            for ((i, c) in s.withIndex()) {
                when (c) {
                    '(', '[', '{', '<' -> depth++
                    ')', ']', '}', '>' -> if (!(c == '>' && i > 0 && s[i - 1] == '-')) depth--
                    ',' -> if (depth == 0) { parts += s.substring(start, i).trim(); start = i + 1 }
                }
            }
            parts += s.substring(start).trim()
            return parts
        }

        /** Число аргументов вызова; угловые скобки не считаются — в аргументах это обычно сравнения. */
        private fun countArgs(s: String, open: Int, close: Int): Int {
            val inner = s.substring(open + 1, close)
            if (inner.isBlank()) return 0
            var depth = 0
            var n = 1
            for (c in inner) when (c) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                ',' -> if (depth == 0) n++
            }
            return n
        }

        /** Строки, символы и комментарии заменяются пробелами той же длины — смещения и номера строк сохраняются. */
        fun blank(code: String): String {
            val sb = StringBuilder(code)
            var i = 0
            fun fill(from: Int, to: Int) { for (k in from until minOf(to, sb.length)) if (sb[k] != '\n') sb[k] = ' ' }
            while (i < code.length) {
                when {
                    code.startsWith("//", i) -> { val e = code.indexOf('\n', i).let { if (it < 0) code.length else it }; fill(i, e); i = e }
                    code.startsWith("/*", i) -> { val e = code.indexOf("*/", i + 2).let { if (it < 0) code.length else it + 2 }; fill(i, e); i = e }
                    code.startsWith("\"\"\"", i) -> { val e = code.indexOf("\"\"\"", i + 3).let { if (it < 0) code.length else it + 3 }; fill(i + 1, e - 1); i = e }
                    code[i] == '"' || code[i] == '\'' -> {
                        val q = code[i]
                        var j = i + 1
                        while (j < code.length && code[j] != q && code[j] != '\n') { if (code[j] == '\\') j++; j++ }
                        fill(i + 1, j)
                        i = j + 1
                    }
                    else -> i++
                }
            }
            return sb.toString()
        }
    }
}
