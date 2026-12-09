package dev.tribeknows.engine.code

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.name

/** Язык файла: определяет способ нарезки. */
enum class CodeLang { JAVA, KOTLIN, MARKDOWN, YAML, PROPERTIES, SQL, XML, GRADLE, TOML, PROTO, TEXT }

/** Файл сервиса, попавший в индекс. [relative] — путь от корня сервиса через `/`. */
data class CodeFile(
    val path: Path,
    val relative: String,
    val lang: CodeLang,
    val size: Long,
    val modified: Long,
    /** Заметка из `.tribe/` (FR-3.4): индексируется как заметка, а не как код. */
    val isNote: Boolean,
)

/**
 * Обход файлов сервиса (FR-4.2): учитываются `.gitignore` от корня репозитория до сервиса и во вложенных
 * каталогах, `.tribeignore`; каталоги сборки, бинарные файлы и файлы с секретами не берутся никогда.
 * Заметки (markdown-файлы в `.tribe` и `.tribe/notes`) индексируются всегда, даже если `.tribe/` исключена из git.
 */
object CodeFiles {
    const val MAX_FILE_BYTES = 1_000_000L
    const val NOTES_DIR = ".tribe"

    private val SKIP_DIRS = setOf(
        ".git", ".hg", ".svn", ".idea", ".vscode", ".gradle", ".kotlin", ".mvn", ".tribe",
        "build", "out", "target", "bin", "dist", "node_modules", ".next", "coverage",
        "__pycache__", ".venv", "venv", ".terraform", ".cache",
    )

    /** Секреты по имени файла: такие файлы не читаются вовсе. */
    private val SECRET_RULES = IgnoreRules.of(
        ".env", ".env.*", "*.env", "*.pem", "*.key", "*.p12", "*.pfx", "*.jks", "*.keystore", "*.truststore",
        "*.crt", "*.cer", "*.der", "id_rsa*", "id_dsa*", "id_ecdsa*", "id_ed25519*", "*.kdbx", ".netrc", ".npmrc",
        ".pgpass", "*.tfstate", "*.tfvars",
    )

    /**
     * `*secret*` и `*credential*` — только для файлов с данными (конфигурация, тексты):
     * исходный код с такими именами (`SecretStore.kt`) секретов не содержит и нужен в индексе.
     */
    private val SECRET_DATA_RULES = IgnoreRules.of("*secret*", "*credential*")
    private val DATA_LANGS = setOf(CodeLang.YAML, CodeLang.PROPERTIES, CodeLang.TEXT, CodeLang.TOML, CodeLang.XML)

    private val BY_EXTENSION = mapOf(
        "java" to CodeLang.JAVA,
        "kt" to CodeLang.KOTLIN,
        "md" to CodeLang.MARKDOWN,
        "markdown" to CodeLang.MARKDOWN,
        "yml" to CodeLang.YAML,
        "yaml" to CodeLang.YAML,
        "properties" to CodeLang.PROPERTIES,
        "sql" to CodeLang.SQL,
        "xml" to CodeLang.XML,
        "kts" to CodeLang.GRADLE,
        "gradle" to CodeLang.GRADLE,
        "groovy" to CodeLang.GRADLE,
        "toml" to CodeLang.TOML,
        "proto" to CodeLang.PROTO,
        "graphql" to CodeLang.TEXT,
        "graphqls" to CodeLang.TEXT,
        "conf" to CodeLang.TEXT,
        "http" to CodeLang.TEXT,
        "txt" to CodeLang.TEXT,
    )

    fun langOf(fileName: String): CodeLang? {
        if (fileName == "Dockerfile" || fileName.startsWith("Dockerfile.")) return CodeLang.TEXT
        if (fileName.endsWith(".gradle.kts")) return CodeLang.GRADLE
        return BY_EXTENSION[fileName.substringAfterLast('.', "").lowercase()]
    }

    /** Имена сравниваются без учёта регистра: файловые системы macOS и Windows его не различают, `.ENV` — это `.env`. */
    fun isSecret(relative: String): Boolean {
        val lower = relative.lowercase()
        if (SECRET_RULES.isIgnored(lower, isDirectory = false)) return true
        val lang = langOf(relative.substringAfterLast('/'))
        return (lang == null || lang in DATA_LANGS) && SECRET_DATA_RULES.isIgnored(lower, isDirectory = false)
    }

    /**
     * Все файлы сервиса для индекса. [exclude] — корни других сервисов внутри этого
     * (модули, зарегистрированные отдельно): их файлы принадлежат им.
     */
    fun list(root: Path, exclude: Set<Path> = emptySet()): List<CodeFile> {
        val out = ArrayList<CodeFile>()
        walk(root, root, initialRules(root), out, exclude)
        listNotes(root, out)
        return out.sortedBy { it.relative }
    }

    /**
     * Проверка отдельного файла по тем же правилам — для пакета изменений от плагина.
     * Возвращает `null`, если файл не должен быть в индексе (или удалён).
     */
    fun check(root: Path, file: Path, exclude: Set<Path> = emptySet()): CodeFile? {
        if (exclude.any { file.startsWith(it) }) return null
        val relPath = runCatching { root.relativize(file) }.getOrNull() ?: return null
        val relative = relPath.toString().replace('\\', '/')
        if (relative.isEmpty() || relative.startsWith("..")) return null
        if (!Files.isRegularFile(file)) return null
        if (relative.split('/').first() == NOTES_DIR) return noteFile(root, file, relative)
        if (isIgnored(root, relative, nestedIsIgnored = true)) return null
        return toCodeFile(file, relative)
    }

    /**
     * Исключён ли путь от корня сервиса правилами обхода: каталоги сборки и служебные, `.gitignore`, `.tribeignore`.
     * Расширение и размер не проверяются — это для агента, который читает и файлы без грамматики.
     * [nestedIsIgnored] — файлы вложенного модуля со своим `.tribe/service.yaml` принадлежат ему.
     */
    fun isIgnored(root: Path, relative: String, nestedIsIgnored: Boolean = false): Boolean {
        val parts = relative.split('/')
        if (parts.dropLast(1).any { isSkippedDir(it) }) return true
        var rules = initialRules(root)
        var dir = root
        for ((i, part) in parts.withIndex()) {
            val rel = parts.take(i + 1).joinToString("/")
            val isLast = i == parts.lastIndex
            if (rules.isIgnored(rel, isDirectory = !isLast)) return true
            if (!isLast) {
                dir = dir.resolve(part)
                // Вложенный модуль со своим `.tribe/service.yaml` — отдельный сервис
                if (nestedIsIgnored && Files.isRegularFile(dir.resolve(NOTES_DIR).resolve("service.yaml"))) return true
                rules = rules.withFile(rel, dir.resolve(".gitignore")).withFile(rel, dir.resolve(".tribeignore"))
            }
        }
        return false
    }

    /** Служебный каталог, в который агент не пишет и не заглядывает: сборка, VCS, настройки IDE. */
    fun isSkippedDir(name: String) = name.lowercase() in SKIP_DIRS

    private fun initialRules(root: Path): IgnoreRules {
        var rules = IgnoreRules.EMPTY
        // `.gitignore` выше корня сервиса (монорепозиторий) действуют на пути относительно своего каталога
        val repoRoot = generateSequence(root.parent) { it.parent }.firstOrNull { Files.exists(it.resolve(".git")) }
        if (repoRoot != null) {
            val chain = generateSequence(root.parent) { it.parent }.takeWhile { it.startsWith(repoRoot) }.toList().reversed()
            for (dir in chain) {
                val toRoot = dir.relativize(root).toString().replace('\\', '/')
                val file = dir.resolve(".gitignore")
                if (!Files.isRegularFile(file)) continue
                // Правило родителя переписывается на пути от корня сервиса: «a/b» из корня репозитория
                // для сервиса в «a» превращается в «b»
                val lines = Files.readAllLines(file).mapNotNull { rebase(it, toRoot) }
                rules = rules.with("", lines)
            }
        }
        return rules.withFile("", root.resolve(".gitignore")).withFile("", root.resolve(".tribeignore"))
    }

    /** Переносит правило `.gitignore` родительского каталога на корень сервиса, лежащий по пути [toRoot]. */
    private fun rebase(line: String, toRoot: String): String? {
        val t = line.trim()
        if (t.isEmpty() || t.startsWith("#")) return null
        val negate = t.startsWith("!")
        val body = t.removePrefix("!")
        val anchored = body.trimEnd('/').contains('/')
        if (!anchored) return t
        val path = body.removePrefix("/")
        val prefix = "$toRoot/"
        return when {
            path.startsWith(prefix) -> (if (negate) "!" else "") + "/" + path.removePrefix(prefix)
            path.startsWith("**/") -> t
            else -> null // правило про другой каталог репозитория
        }
    }

    private fun walk(root: Path, dir: Path, inherited: IgnoreRules, out: MutableList<CodeFile>, exclude: Set<Path>) {
        val relDir = root.relativize(dir).toString().replace('\\', '/')
        val rules = if (dir == root) inherited
        else inherited.withFile(relDir, dir.resolve(".gitignore")).withFile(relDir, dir.resolve(".tribeignore"))
        val children = runCatching { Files.newDirectoryStream(dir).use { it.toList() } }.getOrDefault(emptyList()).sortedBy { it.name }
        for (child in children) {
            val attrs = runCatching { Files.readAttributes(child, BasicFileAttributes::class.java) }.getOrNull() ?: continue
            if (attrs.isSymbolicLink) continue
            val name = child.name
            val relative = if (relDir.isEmpty()) name else "$relDir/$name"
            if (attrs.isDirectory) {
                if (isSkippedDir(name)) continue
                if (rules.isIgnored(relative, isDirectory = true)) continue
                // Вложенный модуль со своим `.tribe/service.yaml` — отдельный сервис со своим индексом
                if (Files.isRegularFile(child.resolve(NOTES_DIR).resolve("service.yaml"))) continue
                if (child in exclude) continue
                walk(root, child, rules, out, exclude)
            } else if (attrs.isRegularFile) {
                if (rules.isIgnored(relative, isDirectory = false)) continue
                toCodeFile(child, relative, attrs)?.let { out += it }
            }
        }
    }

    private fun listNotes(root: Path, out: MutableList<CodeFile>) {
        val dir = root.resolve(NOTES_DIR)
        if (!Files.isDirectory(dir)) return
        Files.walk(dir, 3).use { s ->
            s.filter { Files.isRegularFile(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) }.forEach { f ->
                val relative = root.relativize(f).toString().replace('\\', '/')
                noteFile(root, f, relative)?.let { out += it }
            }
        }
    }

    /** Заметки: markdown-файлы в `.tribe` и в `.tribe/notes` с подкаталогами; служебные подкаталоги (`.tribe/.proposed`) не индексируются. */
    private fun noteFile(root: Path, file: Path, relative: String): CodeFile? {
        val parts = relative.split('/')
        val ok = parts.size == 2 || (parts.size >= 3 && parts[1] == "notes")
        if (!ok || !relative.endsWith(".md")) return null
        return toCodeFile(file, relative)?.copy(isNote = true)
    }

    private fun toCodeFile(file: Path, relative: String, attrs: BasicFileAttributes? = null): CodeFile? {
        val lang = langOf(file.name) ?: return null
        if (isSecret(relative)) return null
        val a = attrs ?: runCatching { Files.readAttributes(file, BasicFileAttributes::class.java) }.getOrNull() ?: return null
        if (a.size() > MAX_FILE_BYTES || a.size() == 0L) return null
        return CodeFile(file, relative, lang, a.size(), a.lastModifiedTime().toMillis(), isNote = false)
    }

    /** Двоичный файл с текстовым расширением: нулевой байт в первых 8 КБ. */
    fun looksBinary(bytes: ByteArray): Boolean {
        val n = minOf(bytes.size, 8192)
        for (i in 0 until n) if (bytes[i] == 0.toByte()) return true
        return false
    }
}
