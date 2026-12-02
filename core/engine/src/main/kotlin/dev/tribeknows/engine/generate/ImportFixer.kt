package dev.tribeknows.engine.generate

import dev.tribeknows.engine.analysis.ServiceScan
import dev.tribeknows.engine.code.CodeFiles
import dev.tribeknows.engine.code.CodeLang

/**
 * Дополнение забытых импортов в сгенерированном файле — без модели.
 * Слабые модели чаще всего ошибаются именно так: `assertThat(...)` или `Assertions.` без импорта.
 * Источник истины — импорты самого сервиса: если имя всегда импортируется из одного места, импорт добавляется.
 *
 * Вторая частая ошибка — импорт по памяти из другой версии библиотеки: `org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest`
 * вместо пакета Spring Boot 4, `javax.validation` вместо `jakarta.validation`, `org.junit.Test` вместо JUnit 5.
 * Такой импорт заменяется на тот, что в сервисе, но только если пакета из импорта в сервисе нет совсем:
 * знакомый пакет означает, что модель могла выбрать другой класс с тем же именем намеренно.
 */
internal class ImportFixer(scan: ServiceScan) {
    /** Простое имя класса → полное имя, если в сервисе оно однозначно. */
    private val types = HashMap<String, String>()
    /** Имя статического метода (Java) → `Класс.метод`. */
    private val statics = HashMap<String, String>()
    /** Пакеты, которые сервис импортирует или объявляет сам. */
    private val packages = HashSet<String>()

    init {
        val typeVotes = HashMap<String, MutableMap<String, Int>>()
        val staticVotes = HashMap<String, MutableMap<String, Int>>()
        for (f in scan.code) {
            PACKAGE.find(f.text)?.let { packages += it.groupValues[1] }
            f.parsed.types.forEach { t -> typeVotes.getOrPut(t.name) { HashMap() }.merge(t.qualifiedName, 100, Int::plus) }
            for (m in IMPORT.findAll(f.text)) {
                val name = m.groupValues[2]
                val static = m.groupValues[1].isNotBlank()
                val owner = name.substringBeforeLast('.')
                packages += if (static) owner.substringBeforeLast('.') else owner
                if (name.endsWith(".*")) continue
                val simple = name.substringAfterLast('.')
                if (static) staticVotes.getOrPut(simple) { HashMap() }.merge(name, 1, Int::plus)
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
        // Статические методы популярных библиотек, которые сервис уже подключил, но этими методами ещё не пользовался
        for ((owner, names) in LIBRARY_STATICS) {
            if (owner.substringBeforeLast('.') !in packages) continue
            names.forEach { statics.putIfAbsent(it, "$owner.$it") }
        }
    }

    fun fix(path: String, code: String): String {
        val lang = CodeFiles.langOf(path.substringAfterLast('/'))
        if (lang != CodeLang.JAVA && lang != CodeLang.KOTLIN) return code
        val java = lang == CodeLang.JAVA
        @Suppress("NAME_SHADOWING") val code = replaceForeignImports(code)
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

    /** Импорт из пакета, которого в сервисе нет, при известном сервису однозначном месте того же имени. */
    private fun replaceForeignImports(code: String): String = IMPORT.replace(code) { m ->
        val name = m.groupValues[2]
        if (name.endsWith(".*")) return@replace m.value
        val static = m.groupValues[1].isNotBlank()
        val owner = name.substringBeforeLast('.')
        val pkg = if (static) owner.substringBeforeLast('.') else owner
        val known = (if (static) statics else types)[name.substringAfterLast('.')]
        if (known == null || known == name || pkg in packages) m.value else m.value.replace(name, known)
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
        private val LIBRARY_STATICS = mapOf(
            "org.assertj.core.api.Assertions" to listOf(
                "assertThat", "assertThatThrownBy", "assertThatCode", "assertThatExceptionOfType", "assertThatNoException",
                "assertThatIllegalArgumentException", "assertThatIllegalStateException", "catchThrowable", "tuple", "entry",
            ),
            "org.mockito.Mockito" to listOf("when", "verify", "mock", "spy", "times", "never", "doReturn", "doThrow", "doNothing", "verifyNoInteractions", "verifyNoMoreInteractions", "reset"),
            "org.mockito.ArgumentMatchers" to listOf("any", "anyInt", "anyLong", "anyString", "anyList", "eq", "argThat", "isNull", "notNull"),
            "org.mockito.BDDMockito" to listOf("given", "willReturn", "willThrow", "then"),
            "org.junit.jupiter.api.Assertions" to listOf("assertEquals", "assertNotEquals", "assertTrue", "assertFalse", "assertNull", "assertNotNull", "assertThrows", "assertSame", "assertAll", "assertDoesNotThrow", "fail"),
        )
        private val KOTLIN_BUILTINS = setOf(
            "Any", "Unit", "Int", "List", "Map", "Set", "MutableList", "MutableMap", "MutableSet", "Array", "Pair", "Triple", "Nothing",
            "Collection", "Sequence", "Char",
        )
    }
}
