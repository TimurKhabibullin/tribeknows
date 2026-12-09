package dev.tribeknows.engine.analysis

import dev.tribeknows.protocol.Dependency
import org.w3c.dom.Element
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory

/** Сведения из файлов сборки (FR-3.1): зависимости с версиями, версии Java, Kotlin и Spring Boot. */
data class BuildInfo(
    val tool: String?,
    val dependencies: List<Dependency>,
    val javaVersion: String?,
    val kotlinVersion: String?,
    val springBootVersion: String?,
)

/**
 * Разбор Gradle (Kotlin и Groovy DSL, каталог версий `libs.versions.toml`) и Maven без запуска сборки:
 * регулярные выражения и XML. Неразобранное просто пропускается — это факты для заметок, а не сборка.
 */
object BuildFiles {
    private val CONFIGS = "implementation|api|compileOnly|runtimeOnly|testImplementation|testRuntimeOnly|testCompileOnly|" +
        "annotationProcessor|testAnnotationProcessor|kapt|ksp|developmentOnly|testFixturesImplementation|integrationTestImplementation|compile|testCompile"
    private val STRING_DEP = Regex("""\b($CONFIGS)\s*\(?\s*(?:platform\(|enforcedPlatform\()?\s*["']([^"':\s]+):([^"':\s]+)(?::([^"'\s]+))?["']""")
    private val CATALOG_DEP = Regex("""\b($CONFIGS)\s*\(\s*(?:platform\(|enforcedPlatform\()?\s*libs\.([\w.]+?)(?:\.get\(\))?\s*\)""")
    private val KOTLIN_DEP = Regex("""\b($CONFIGS)\s*\(\s*kotlin\(\s*"([\w-]+)"\s*\)""")
    private val PLUGIN_VERSION = Regex("""\bid\s*\(?\s*["']([\w.-]+)["']\s*\)?\s*version\s*["']([^"']+)["']""")
    private val KOTLIN_PLUGIN = Regex("""\bkotlin\s*\(\s*"[\w.-]+"\s*\)\s*version\s*"([^"]+)"""")
    private val CATALOG_PLUGIN = Regex("""\balias\s*\(\s*libs\.plugins\.([\w.]+)\s*\)""")
    private val JAVA_VERSION = listOf(
        Regex("""JavaLanguageVersion\.of\(\s*(\d+)\s*\)"""),
        Regex("""jvmToolchain\(\s*(\d+)\s*\)"""),
        Regex("""(?:source|target)Compatibility\s*=\s*JavaVersion\.VERSION_(\d+)"""),
        Regex("""(?:source|target)Compatibility\s*=\s*['"]?(\d+)['"]?"""),
    )

    fun read(root: Path, buildFiles: List<String>): BuildInfo {
        val catalog = findCatalog(root)?.let { Catalog.parse(Files.readString(it)) } ?: Catalog.EMPTY
        val deps = ArrayList<Dependency>()
        var java: String? = null
        var kotlin: String? = null
        var boot: String? = null
        var tool: String? = null
        for (rel in buildFiles.sortedBy { it.count { c -> c == '/' } }) {
            val name = rel.substringAfterLast('/')
            val file = root.resolve(rel)
            val text = runCatching { Files.readString(file) }.getOrNull() ?: continue
            when {
                name == "build.gradle.kts" || name == "build.gradle" -> {
                    tool = tool ?: if (name.endsWith(".kts")) "Gradle (Kotlin DSL)" else "Gradle (Groovy DSL)"
                    deps += gradleDependencies(text, rel, catalog)
                    java = java ?: JAVA_VERSION.firstNotNullOfOrNull { it.find(text)?.groupValues?.get(1) }
                    kotlin = kotlin ?: KOTLIN_PLUGIN.find(text)?.groupValues?.get(1)
                    for (m in PLUGIN_VERSION.findAll(text)) {
                        if (m.groupValues[1] == "org.springframework.boot") boot = boot ?: m.groupValues[2]
                        if (m.groupValues[1].startsWith("org.jetbrains.kotlin")) kotlin = kotlin ?: m.groupValues[2]
                    }
                    for (m in CATALOG_PLUGIN.findAll(text)) {
                        val p = catalog.plugin(m.groupValues[1]) ?: continue
                        if (p.first == "org.springframework.boot") boot = boot ?: p.second
                        if (p.first.startsWith("org.jetbrains.kotlin")) kotlin = kotlin ?: p.second
                    }
                }
                name == "pom.xml" -> {
                    tool = tool ?: "Maven"
                    val pom = runCatching { maven(text, rel, file) }.getOrNull() ?: continue
                    deps += pom.dependencies
                    java = java ?: pom.javaVersion
                    kotlin = kotlin ?: pom.kotlinVersion
                    boot = boot ?: pom.springBootVersion
                }
            }
        }
        return BuildInfo(tool, deps.distinctBy { Triple(it.group, it.artifact, it.configuration) }, java, kotlin, boot)
    }

    private fun gradleDependencies(text: String, file: String, catalog: Catalog): List<Dependency> {
        val out = ArrayList<Dependency>()
        val code = text.lines().filterNot { it.trim().startsWith("//") }.joinToString("\n")
        for (m in STRING_DEP.findAll(code)) {
            out += Dependency(m.groupValues[2], m.groupValues[3], m.groupValues[4].ifEmpty { null }, m.groupValues[1], file)
        }
        for (m in CATALOG_DEP.findAll(code)) {
            val lib = catalog.library(m.groupValues[2]) ?: continue
            out += Dependency(lib.group, lib.artifact, lib.version, m.groupValues[1], file)
        }
        for (m in KOTLIN_DEP.findAll(code)) {
            out += Dependency("org.jetbrains.kotlin", "kotlin-${m.groupValues[2]}", null, m.groupValues[1], file)
        }
        return out
    }

    /** Каталог версий: у сервиса или выше, до корня репозитория (монорепозиторий). */
    private fun findCatalog(root: Path): Path? {
        var dir: Path? = root
        while (dir != null) {
            val f = dir.resolve("gradle").resolve("libs.versions.toml")
            if (Files.isRegularFile(f)) return f
            if (Files.exists(dir.resolve(".git"))) return null
            dir = dir.parent
        }
        return null
    }

    private data class Pom(val dependencies: List<Dependency>, val javaVersion: String?, val kotlinVersion: String?, val springBootVersion: String?)

    private fun parsePom(text: String): Element {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            // Внешние сущности не загружаются: файл чужой
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isExpandEntityReferences = false
            setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }
        return factory.newDocumentBuilder().parse(text.byteInputStream()).documentElement
    }

    private fun properties(project: Element): Map<String, String> {
        val props = HashMap<String, String>()
        child(project, "properties")?.let { p ->
            val nodes = p.childNodes
            for (i in 0 until nodes.length) (nodes.item(i) as? Element)?.let { props[it.tagName] = it.textContent.trim() }
        }
        return props
    }

    private fun maven(text: String, file: String, path: Path): Pom {
        val project = parsePom(text)
        val props = HashMap<String, String>()
        var boot: String? = null
        // Модуль многомодульного проекта: версии Spring Boot и Java обычно в родительском pom.xml
        var parent = child(project, "parent")
        var dir = path.parent
        var depth = 0
        while (parent != null && depth < 4) {
            if (text(parent, "groupId") == "org.springframework.boot") {
                boot = boot ?: text(parent, "version")
                break
            }
            val parentFile = dir.resolve(text(parent, "relativePath") ?: "../pom.xml").normalize().let { if (Files.isDirectory(it)) it.resolve("pom.xml") else it }
            if (!Files.isRegularFile(parentFile)) break
            val parentPom = runCatching { parsePom(Files.readString(parentFile)) }.getOrNull() ?: break
            properties(parentPom).forEach { (k, v) -> props.putIfAbsent(k, v) }
            parent = child(parentPom, "parent")
            dir = parentFile.parent
            depth++
        }
        props.putAll(properties(project))
        props["project.version"] = text(project, "version") ?: ""
        fun resolve(v: String?): String? = v?.let { Regex("""\$\{([^}]+)}""").replace(it) { m -> props[m.groupValues[1]] ?: m.value } }

        val deps = ArrayList<Dependency>()
        child(project, "dependencies")?.let { list ->
            val nodes = list.getElementsByTagName("dependency")
            for (i in 0 until nodes.length) {
                val d = nodes.item(i) as Element
                val g = text(d, "groupId") ?: continue
                val a = text(d, "artifactId") ?: continue
                deps += Dependency(resolve(g)!!, resolve(a)!!, resolve(text(d, "version")), text(d, "scope") ?: "compile", file)
            }
        }
        val java = props["java.version"] ?: props["maven.compiler.release"] ?: props["maven.compiler.source"]
        return Pom(deps, java, props["kotlin.version"], boot ?: props["spring-boot.version"])
    }

    private fun child(e: Element, tag: String): Element? {
        val nodes = e.childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n is Element && n.tagName == tag) return n
        }
        return null
    }

    private fun text(e: Element, tag: String): String? = child(e, tag)?.textContent?.trim()?.takeIf { it.isNotEmpty() }

    data class Library(val group: String, val artifact: String, val version: String?)

    /** Каталог версий Gradle: `[versions]`, `[libraries]`, `[plugins]`. */
    class Catalog(
        private val versions: Map<String, String>,
        private val libraries: Map<String, Library>,
        private val plugins: Map<String, Pair<String, String?>>,
    ) {
        /** `libs.mapstruct.processor` → ключ `mapstruct-processor`: точки, дефисы и подчёркивания равнозначны. */
        fun library(accessor: String): Library? = libraries[norm(accessor)]

        fun plugin(accessor: String): Pair<String, String?>? = plugins[norm(accessor)]

        companion object {
            val EMPTY = Catalog(emptyMap(), emptyMap(), emptyMap())

            private fun norm(key: String) = key.replace('-', '.').replace('_', '.').lowercase()

            private val ENTRY = Regex("""^\s*([\w.-]+)\s*=\s*(.+?)\s*$""")
            private fun field(body: String, name: String): String? =
                Regex("""\b${Regex.escape(name)}\s*=\s*"([^"]*)"""").find(body)?.groupValues?.get(1)

            fun parse(text: String): Catalog {
                val versions = HashMap<String, String>()
                val libsRaw = HashMap<String, String>()
                val pluginsRaw = HashMap<String, String>()
                var section = ""
                for (raw in text.lines()) {
                    val line = raw.substringBefore('#').trim()
                    if (line.isEmpty()) continue
                    if (line.startsWith("[")) {
                        section = line.trim('[', ']').trim()
                        continue
                    }
                    val m = ENTRY.find(line) ?: continue
                    val key = m.groupValues[1]
                    val value = m.groupValues[2]
                    when (section) {
                        "versions" -> versions[key] = value.trim('"')
                        "libraries" -> libsRaw[key] = value
                        "plugins" -> pluginsRaw[key] = value
                    }
                }
                fun version(body: String): String? =
                    field(body, "version.ref")?.let { versions[it] } ?: field(body, "version") ?: Regex("""version\s*=\s*\{\s*ref\s*=\s*"([^"]+)"""").find(body)?.groupValues?.get(1)?.let { versions[it] }
                val libraries = libsRaw.mapNotNull { (key, body) ->
                    val lib = if (body.startsWith("\"")) {
                        val parts = body.trim('"').split(':')
                        if (parts.size < 2) null else Library(parts[0], parts[1], parts.getOrNull(2))
                    } else {
                        val module = field(body, "module")
                        val (g, a) = if (module != null) module.substringBefore(':') to module.substringAfter(':')
                        else (field(body, "group") ?: return@mapNotNull null) to (field(body, "name") ?: return@mapNotNull null)
                        Library(g, a, version(body))
                    }
                    lib?.let { norm(key) to it }
                }.toMap()
                val plugins = pluginsRaw.mapNotNull { (key, body) ->
                    if (body.startsWith("\"")) {
                        val parts = body.trim('"').split(':')
                        norm(key) to (parts[0] to parts.getOrNull(1))
                    } else {
                        val id = field(body, "id") ?: return@mapNotNull null
                        norm(key) to (id to version(body))
                    }
                }.toMap()
                return Catalog(versions, libraries, plugins)
            }
        }
    }
}
