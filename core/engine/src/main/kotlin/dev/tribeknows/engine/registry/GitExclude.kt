package dev.tribeknows.engine.registry

import java.nio.file.Files
import java.nio.file.Path

/**
 * Исключение `.tribe/` из git через локальный `.git/info/exclude` (FR-3.8):
 * отслеживаемый `.gitignore` репозитория не меняется.
 */
object GitExclude {
    fun ensureExcluded(serviceRoot: Path, pattern: String) {
        val gitDir = findGitDir(serviceRoot) ?: return
        val repoRoot = gitDir.parent
        // В монорепозитории путь модуля указывается относительно корня репозитория
        val relative = repoRoot.relativize(serviceRoot).toString().replace('\\', '/')
        val line = if (relative.isEmpty()) "/$pattern" else "/$relative/$pattern"
        val exclude = gitDir.resolve("info").resolve("exclude")
        Files.createDirectories(exclude.parent)
        val existing = if (Files.isRegularFile(exclude)) Files.readAllLines(exclude) else emptyList()
        if (existing.any { it.trim() == line }) return
        val prefix = if (existing.isNotEmpty() && existing.last().isNotEmpty()) "\n" else ""
        Files.writeString(
            exclude,
            prefix + "# TribeKnows: заметки и настройки сервиса\n$line\n",
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.APPEND,
        )
    }

    /** Убирает исключение, добавленное [ensureExcluded], вместе с комментарием TribeKnows над ним. */
    fun remove(serviceRoot: Path, pattern: String) {
        val gitDir = findGitDir(serviceRoot) ?: return
        val relative = gitDir.parent.relativize(serviceRoot).toString().replace('\\', '/')
        val line = if (relative.isEmpty()) "/$pattern" else "/$relative/$pattern"
        val exclude = gitDir.resolve("info").resolve("exclude")
        if (!Files.isRegularFile(exclude)) return
        val lines = Files.readAllLines(exclude)
        val out = ArrayList<String>()
        for ((i, l) in lines.withIndex()) {
            if (l.trim() == line) continue
            if (l.startsWith("# TribeKnows") && lines.getOrNull(i + 1)?.trim() == line) continue
            out += l
        }
        if (out.size != lines.size) Files.write(exclude, out)
    }

    /** Каталог `.git` (обычный репозиторий). Рабочие деревья с файлом `.git` пропускаются. */
    private fun findGitDir(start: Path): Path? {
        var dir: Path? = start
        while (dir != null) {
            val git = dir.resolve(".git")
            if (Files.isDirectory(git)) return git
            dir = dir.parent
        }
        return null
    }
}
