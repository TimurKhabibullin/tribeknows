package dev.tribeknows.engine.registry

import java.nio.file.Files
import java.nio.file.Path

/** Модули монорепозитория из настроек Gradle и Maven (FR-1.3). */
object BuildModules {
    private val gradleInclude = Regex("""include\s*\(?([^)\n]*)\)?""")
    private val quoted = Regex("""["']([^"']+)["']""")
    private val projectDir = Regex("""project\(\s*["']([^"']+)["']\s*\)\.projectDir\s*=\s*(?:file\(\s*)?["']([^"']+)["']""")
    private val mavenModule = Regex("""<module>\s*([^<\s]+)\s*</module>""")

    /** Пары «имя модуля — папка». Корень не включается. Модули без папки пропускаются. */
    fun find(root: Path): List<Pair<String, Path>> {
        val found = LinkedHashMap<Path, String>()
        for (file in listOf("settings.gradle.kts", "settings.gradle")) {
            val f = root.resolve(file)
            if (!Files.isRegularFile(f)) continue
            val text = stripComments(Files.readString(f))
            val customDirs = projectDir.findAll(text).associate { it.groupValues[1].trimStart(':') to it.groupValues[2] }
            for (m in gradleInclude.findAll(text)) {
                for (q in quoted.findAll(m.groupValues[1])) {
                    val gradlePath = q.groupValues[1].trimStart(':')
                    if (gradlePath.isBlank()) continue
                    val dir = root.resolve(customDirs[gradlePath] ?: gradlePath.replace(':', '/')).normalize()
                    if (Files.isDirectory(dir)) found.putIfAbsent(dir, gradlePath.substringAfterLast(':'))
                }
            }
        }
        val pom = root.resolve("pom.xml")
        if (Files.isRegularFile(pom)) {
            for (m in mavenModule.findAll(Files.readString(pom))) {
                val dir = root.resolve(m.groupValues[1]).normalize()
                if (Files.isDirectory(dir)) found.putIfAbsent(dir, dir.fileName.toString())
            }
        }
        return found.map { (dir, name) -> name to Registry.normalize(dir) }
    }

    private fun stripComments(text: String): String =
        text.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "").lines().joinToString("\n") { it.substringBefore("//") }
}
