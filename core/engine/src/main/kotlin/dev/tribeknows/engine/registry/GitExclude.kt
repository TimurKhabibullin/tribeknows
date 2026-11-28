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
