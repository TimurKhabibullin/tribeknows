package dev.tribeknows.engine.code

import java.nio.file.Files
import java.nio.file.Path

/**
 * Правила исключения в синтаксисе `.gitignore`: `*`, `?`, `[...]`, `**`, `!` для отмены,
 * `/` в конце — только каталоги, `/` в начале или середине — путь от каталога файла правил.
 * Побеждает последнее совпавшее правило.
 */
class IgnoreRules private constructor(private val rules: List<Rule>) {

    private data class Rule(
        /** Каталог файла правил относительно корня обхода, с `/` в конце или пустой. */
        val base: String,
        val regex: Regex,
        val negate: Boolean,
        val dirOnly: Boolean,
    )

    /** @param relative путь от корня обхода через `/` */
    fun isIgnored(relative: String, isDirectory: Boolean): Boolean {
        var ignored = false
        for (r in rules) {
            if (r.dirOnly && !isDirectory) continue
            if (r.base.isNotEmpty() && !relative.startsWith(r.base)) continue
            val local = relative.removePrefix(r.base)
            if (r.regex.matches(local)) ignored = !r.negate
        }
        return ignored
    }

    /** Добавляет правила файла `file`, лежащего в каталоге `base` (относительно корня обхода). */
    fun with(base: String, lines: List<String>): IgnoreRules {
        val prefix = if (base.isEmpty()) "" else base.trimEnd('/') + "/"
        val added = lines.mapNotNull { parse(prefix, it) }
        return if (added.isEmpty()) this else IgnoreRules(rules + added)
    }

    fun withFile(base: String, file: Path): IgnoreRules =
        if (Files.isRegularFile(file)) with(base, runCatching { Files.readAllLines(file) }.getOrDefault(emptyList())) else this

    companion object {
        val EMPTY = IgnoreRules(emptyList())

        fun of(vararg lines: String) = EMPTY.with("", lines.toList())

        private fun parse(base: String, raw: String): Rule? {
            var line = raw.trimEnd()
            if (line.isEmpty() || line.startsWith("#")) return null
            if (line.startsWith("\\#") || line.startsWith("\\!")) line = line.substring(1)
            var negate = false
            if (line.startsWith("!")) {
                negate = true
                line = line.substring(1)
            }
            var dirOnly = false
            if (line.endsWith("/")) {
                dirOnly = true
                line = line.trimEnd('/')
            }
            if (line.isEmpty()) return null
            // Правило без `/` внутри действует на любой глубине, иначе — от каталога файла правил
            val anchored = line.contains('/')
            line = line.removePrefix("/")
            val body = glob(line)
            val regex = if (anchored) Regex(body) else Regex("(?:.*/)?$body")
            return Rule(base, regex, negate, dirOnly)
        }

        private fun glob(pattern: String): String {
            val sb = StringBuilder()
            var i = 0
            while (i < pattern.length) {
                val c = pattern[i]
                when {
                    pattern.startsWith("**/", i) -> {
                        sb.append("(?:.*/)?")
                        i += 3
                        continue
                    }
                    pattern.startsWith("/**", i) && i + 3 == pattern.length -> {
                        sb.append("/.*")
                        i += 3
                        continue
                    }
                    pattern.startsWith("**", i) -> {
                        sb.append(".*")
                        i += 2
                        continue
                    }
                    c == '*' -> sb.append("[^/]*")
                    c == '?' -> sb.append("[^/]")
                    c == '[' -> {
                        val end = pattern.indexOf(']', i + 1)
                        if (end < 0) sb.append("\\[") else {
                            var cls = pattern.substring(i + 1, end)
                            if (cls.startsWith("!")) cls = "^" + cls.substring(1)
                            sb.append('[').append(cls.replace("\\", "\\\\")).append(']')
                            i = end + 1
                            continue
                        }
                    }
                    c == '\\' && i + 1 < pattern.length -> {
                        sb.append(Regex.escape(pattern[i + 1].toString()))
                        i += 2
                        continue
                    }
                    else -> sb.append(Regex.escape(c.toString()))
                }
                i++
            }
            return sb.toString()
        }
    }
}
