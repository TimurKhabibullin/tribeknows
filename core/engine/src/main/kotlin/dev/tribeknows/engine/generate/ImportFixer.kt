package dev.tribeknows.engine.generate

import dev.tribeknows.engine.analysis.ServiceScan
import dev.tribeknows.engine.code.CodeFiles
import dev.tribeknows.engine.code.CodeLang

/**
 * Дополнение забытых импортов в сгенерированном файле — без модели.
 * Слабые модели чаще всего ошибаются именно так: `assertThat(...)` или `Assertions.` без импорта.
 * Источник истины — импорты самого сервиса: если имя всегда импортируется из одного места, импорт добавляется.
 */
internal class ImportFixer(scan: ServiceScan) {
    /** Простое имя класса → полное имя, если в сервисе оно однозначно. */
    private val types = HashMap<String, String>()
    /** Имя статического метода (Java) → `Класс.метод`. */
    private val statics = HashMap<String, String>()

    init {
        val typeVotes = HashMap<String, MutableMap<String, Int>>()
        val staticVotes = HashMap<String, MutableMap<String, Int>>()
        for (f in scan.code) {
            f.parsed.types.forEach { t -> typeVotes.getOrPut(t.name) { HashMap() }.merge(t.qualifiedName, 100, Int::plus) }
            for (m in IMPORT.findAll(f.text)) {
                val name = m.groupValues[2]
                if (name.endsWith(".*")) continue
                val simple = name.substringAfterLast('.')
                if (m.groupValues[1].isNotBlank()) staticVotes.getOrPut(simple) { HashMap() }.merge(name, 1, Int::plus)
                else typeVotes.getOrPut(simple) { HashMap() }.merge(name, 1, Int::plus)
            }
        }
        fun pick(votes: Map<String, MutableMap<String, Int>>, into: MutableMap<String, String>) {
            for ((simple, v) in votes) {
                val best = v.maxByOrNull { it.value } ?: continue
                // Неоднозначные имена (два разных `Mapper`) не трогаем
                if (v.size == 1 || best.value >= 3 * (v.values.sum() - best.value)) into[simple] = best.key
            }
        }
        pick(typeVotes, types)
        pick(staticVotes, statics)
    }

    fun fix(path: String, code: String): String {
        val lang = CodeFiles.langOf(path.substringAfterLast('/'))
        if (lang != CodeLang.JAVA && lang != CodeLang.KOTLIN) return code
        val java = lang == CodeLang.JAVA
        val body = stripLiteralsAndComments(code)
        val pkg = PACKAGE.find(code)?.groupValues?.get(1)
        val imported = IMPORT.findAll(code).map { it.groupValues[2] }.toSet()
        val importedSimple = imported.map { it.substringAfterLast('.') }.toSet()
        val wildcards = imported.filter { it.endsWith(".*") }.map { it.removeSuffix(".*") }
        val declared = DECLARED.findAll(body).map { it.groupValues[2] }.toSet()

        val add = LinkedHashSet<String>()
        for (name in TYPE_USE.findAll(body).map { it.value }.toSet()) {
            if (name in importedSimple || name in declared || name in JAVA_LANG || (!java && name in KOTLIN_BUILTINS)) continue
            val fqn = types[name] ?: continue
            val owner = fqn.substringBeforeLast('.')
            if (owner == pkg || owner in wildcards) continue
            add += if (java) "import $fqn;" else "import $fqn"
        }
        if (java) {
            for (name in CALL.findAll(body).map { it.groupValues[1] }.toSet()) {
                if (name in importedSimple) continue
                val fqn = statics[name] ?: continue
                if (Regex("\\b${Regex.escape(name)}\\s*\\([^)]*\\)\\s*(throws[^{]*)?\\{").containsMatchIn(body)) continue
                add += "import static $fqn;"
            }
        }
        if (add.isEmpty()) return code
        val lines = code.lines().toMutableList()
        val lastImport = lines.indexOfLast { it.trimStart().startsWith("import ") }
        val at = if (lastImport >= 0) lastImport + 1 else lines.indexOfFirst { it.trimStart().startsWith("package ") }.let { if (it >= 0) it + 1 else 0 }
        lines.addAll(at, (if (lastImport < 0) listOf("") else emptyList()) + add.sorted())
        return lines.joinToString("\n")
    }

    /** Строки и комментарии не должны давать ложных «использований». */
    private fun stripLiteralsAndComments(code: String): String = code
        .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
        .replace(Regex("//[^\\n]*"), " ")
        .replace(Regex("\"\"\"[\\s\\S]*?\"\"\""), "\"\"")
        .replace(Regex("\"(?:\\\\.|[^\"\\\\\\n])*\""), "\"\"")
        .lines().filterNot { it.trimStart().startsWith("import ") || it.trimStart().startsWith("package ") }.joinToString("\n")

    companion object {
        private val IMPORT = Regex("(?m)^\\s*import\\s+(static\\s+)?([\\w.]+(?:\\.\\*)?)\\s*;?")
        private val PACKAGE = Regex("(?m)^\\s*package\\s+([\\w.]+)")
        private val TYPE_USE = Regex("(?<![\\w.])[A-Z][A-Za-z0-9_]*\\b")
        private val CALL = Regex("(?<![\\w.])([a-z][A-Za-z0-9_]*)\\s*\\(")
        private val DECLARED = Regex("\\b(class|interface|enum|record|object|typealias)\\s+([A-Z][A-Za-z0-9_]*)")
        private val JAVA_LANG = setOf(
            "String", "Integer", "Long", "Double", "Float", "Boolean", "Character", "Byte", "Short", "Object", "Class", "Void",
            "Math", "System", "Thread", "Exception", "RuntimeException", "IllegalArgumentException", "IllegalStateException",
            "NullPointerException", "Override", "Deprecated", "SuppressWarnings", "Iterable", "Comparable", "Runnable", "Number",
            "StringBuilder", "Error", "Throwable", "Record", "Enum", "FunctionalInterface", "SafeVarargs",
        )
        private val KOTLIN_BUILTINS = setOf(
            "Any", "Unit", "Int", "List", "Map", "Set", "MutableList", "MutableMap", "MutableSet", "Array", "Pair", "Triple", "Nothing",
            "Collection", "Sequence", "Char",
        )
    }
}
