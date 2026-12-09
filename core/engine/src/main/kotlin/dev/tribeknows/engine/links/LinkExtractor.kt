package dev.tribeknows.engine.links

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import com.charleskorn.kaml.YamlTaggedNode
import dev.tribeknows.engine.analysis.BuildFiles
import dev.tribeknows.engine.code.CodeFiles
import dev.tribeknows.engine.code.CodeLang
import dev.tribeknows.protocol.LinkEvidence
import dev.tribeknows.protocol.LinkKind
import dev.tribeknows.protocol.Service
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory

/** Сторона связи, найденная в одном сервисе. */
internal enum class Role {
    /** Вызывает, отправляет, использует. */
    USES,
    /** Принимает вызовы, читает сообщения, публикует библиотеку или спецификацию. */
    SERVES,
}

internal data class Signal(val kind: LinkKind, val key: String, val role: Role, val evidence: LinkEvidence)

/** Что известно о сервисе для сопоставления: его имена и найденные сигналы. */
internal data class ServiceProfile(
    val service: Service,
    /** Имена, под которыми сервис знают другие: имя в реестре, папка, `spring.application.name`, артефакт сборки. */
    val aliases: Set<String>,
    /** Координаты артефактов сервиса: `group:artifact` и просто `artifact`. */
    val artifacts: Set<String>,
    val signals: List<Signal>,
)

/** Связь, найденная сопоставлением двух профилей. */
internal data class FoundLink(val from: Service, val to: Service, val kind: LinkKind, val detail: String, val evidence: List<LinkEvidence>)

/**
 * Детерминированный поиск связей (FR-5.1, ADR 0011): без LLM, регулярные выражения по коду и разбор конфигурации.
 * Тесты не просматриваются: в них адреса и топики часто подменены.
 */
internal object LinkExtractor {
    private val yaml = Yaml.default

    // ---------- Профиль сервиса ----------

    fun profile(service: Service, exclude: Set<Path> = emptySet()): ServiceProfile {
        val root = Path.of(service.rootPath)
        val files = CodeFiles.list(root, exclude).filter { !it.isNote && !isTest(it.relative) }
        val texts = files.mapNotNull { f -> runCatching { Files.readString(f.path) }.getOrNull()?.let { f to it } }
        val config = HashMap<String, String>()
        texts.filter { (f, _) -> isSpringConfig(f.relative) }.sortedBy { (f, _) -> f.relative.count { it == '/' } }.forEach { (f, text) ->
            val flat = if (f.lang == CodeLang.PROPERTIES) properties(text) else flattenYaml(text)
            flat.forEach { (k, v) -> config.putIfAbsent(k, v) }
        }
        val aliases = LinkedHashSet<String>()
        aliases += service.name.lowercase()
        root.fileName?.toString()?.lowercase()?.let { aliases += it }
        config["spring.application.name"]?.let { aliases += it.lowercase() }
        val artifacts = LinkedHashSet<String>()
        ownArtifacts(root).forEach { (group, artifact) ->
            artifacts += artifact
            if (group != null) artifacts += "$group:$artifact"
            aliases += artifact.lowercase()
        }

        val signals = ArrayList<Signal>()
        fun ev(rel: String, line: Int, text: String) = LinkEvidence(service.id, rel, line, text.trim().take(200))
        for ((f, text) in texts) {
            val lines = text.lines()
            when (f.lang) {
                CodeLang.JAVA, CodeLang.KOTLIN -> {
                    val constants = constants(text)
                    fun resolve(raw: String) = resolve(raw, config, constants)
                    lines.forEachIndexed { i, line ->
                        for (m in URL_HOST.findAll(line)) host(m.groupValues[1])?.let { signals += Signal(LinkKind.HTTP, it, Role.USES, ev(f.relative, i + 1, line)) }
                    }
                    // Адрес из реестра сервисов: discoveryClient.getInstances("customers-service"), loadBalancer.choose("…")
                    for (m in DISCOVERY.findAll(text)) {
                        val line = lineOf(text, m.range.first)
                        host(m.groupValues[1])?.let { signals += Signal(LinkKind.HTTP, it, Role.USES, ev(f.relative, line, lines[line - 1])) }
                    }
                    for (m in FEIGN.findAll(text)) {
                        val args = m.groupValues[1]
                        val name = (NAMED_ARG("name").find(args) ?: NAMED_ARG("value").find(args) ?: FIRST_STRING.find(args))?.groupValues?.get(1)
                        val target = name?.let(::resolve)?.lowercase()
                        if (!target.isNullOrBlank()) signals += Signal(LinkKind.HTTP, target, Role.USES, ev(f.relative, lineOf(text, m.range.first), lines[lineOf(text, m.range.first) - 1]))
                    }
                    for (m in KAFKA_LISTENER.findAll(text)) {
                        val line = lineOf(text, m.range.first)
                        topicArgs(m.groupValues[1], listOf("topics", "value")).mapNotNull(::resolve).forEach {
                            signals += Signal(LinkKind.KAFKA, it, Role.SERVES, ev(f.relative, line, lines[line - 1]))
                        }
                    }
                    if ("KafkaTemplate" in text || "KafkaProducer" in text || "ProducerRecord" in text) {
                        for (m in KAFKA_SEND.findAll(text)) {
                            val topic = (m.groupValues[1].ifEmpty { null } ?: constants[m.groupValues[2]])?.let(::resolve) ?: continue
                            val line = lineOf(text, m.range.first)
                            signals += Signal(LinkKind.KAFKA, topic, Role.USES, ev(f.relative, line, lines[line - 1]))
                        }
                    }
                    for (m in RABBIT_LISTENER.findAll(text)) {
                        val line = lineOf(text, m.range.first)
                        STRING.findAll(m.groupValues[1]).map { it.groupValues[1] }.mapNotNull(::resolve).toSet().forEach {
                            signals += Signal(LinkKind.RABBIT, it, Role.SERVES, ev(f.relative, line, lines[line - 1]))
                        }
                    }
                    for (m in RABBIT_SEND.findAll(text)) {
                        val line = lineOf(text, m.range.first)
                        // Последний аргумент — само сообщение; ключи — обменник, ключ маршрутизации или очередь
                        val args = splitArgs(m.groupValues[1]).dropLast(1)
                        args.mapNotNull { a -> STRING.matchEntire(a.trim())?.groupValues?.get(1) ?: constants[a.trim()] }.mapNotNull(::resolve).forEach {
                            signals += Signal(LinkKind.RABBIT, it, Role.USES, ev(f.relative, line, lines[line - 1]))
                        }
                    }
                    for (m in GRPC_STUB.findAll(text)) {
                        val line = lineOf(text, m.range.first)
                        signals += Signal(LinkKind.GRPC, m.groupValues[1], Role.USES, ev(f.relative, line, lines[line - 1]))
                    }
                    for (m in GRPC_IMPL.findAll(text)) {
                        val line = lineOf(text, m.range.first)
                        signals += Signal(LinkKind.GRPC, m.groupValues[1].ifEmpty { m.groupValues[2] }, Role.SERVES, ev(f.relative, line, lines[line - 1]))
                    }
                }
                CodeLang.YAML, CodeLang.PROPERTIES -> {
                    if (isSpringConfig(f.relative)) {
                        lines.forEachIndexed { i, line ->
                            if (line.trimStart().startsWith("#")) return@forEachIndexed
                            for (m in URL_HOST.findAll(line)) host(m.groupValues[1])?.let { signals += Signal(LinkKind.HTTP, it, Role.USES, ev(f.relative, i + 1, line)) }
                        }
                    }
                    if (f.lang == CodeLang.YAML && isOpenApi(text)) openApiTitle(text)?.let { title ->
                        val role = if (servesSpec(text, texts)) Role.SERVES else Role.USES
                        signals += Signal(LinkKind.OPENAPI, title, role, ev(f.relative, 1, "OpenAPI: $title"))
                    }
                }
                else -> Unit
            }
        }
        // Spring Cloud Stream: `bindings.<имя>-out-0.destination` — отправка, `-in-0` — чтение
        for ((key, value) in config) {
            val m = STREAM_BINDING.matchEntire(key) ?: continue
            val role = if (m.groupValues[1].contains("-out-") || m.groupValues[1].endsWith("output")) Role.USES else Role.SERVES
            val kind = if (config.keys.any { it.startsWith("spring.cloud.stream.rabbit") } || config["spring.cloud.stream.default-binder"] == "rabbit") LinkKind.RABBIT else LinkKind.KAFKA
            signals += Signal(kind, value, role, LinkEvidence(service.id, "application.yml", 1, "$key: $value"))
        }
        // Зависимости сборки — кандидаты в общие библиотеки
        val buildFiles = files.filter { it.relative.substringAfterLast('/') in BUILD_NAMES }.map { it.relative }
        BuildFiles.read(root, buildFiles).dependencies.forEach { d ->
            signals += Signal(LinkKind.LIBRARY, "${d.group}:${d.artifact}", Role.USES, LinkEvidence(service.id, d.file, 1, "${d.configuration} ${d.group}:${d.artifact}"))
        }
        return ServiceProfile(service, aliases, artifacts, signals.distinctBy { listOf(it.kind, it.key, it.role, it.evidence.path, it.evidence.line) })
    }

    // ---------- Сопоставление ----------

    fun match(profiles: List<ServiceProfile>): List<FoundLink> {
        val out = LinkedHashMap<List<String>, FoundLink>()
        fun add(from: ServiceProfile, to: ServiceProfile, kind: LinkKind, detail: String, evidence: List<LinkEvidence>) {
            if (from.service.id == to.service.id) return
            val key = listOf(from.service.id, to.service.id, kind.name, detail)
            val prev = out[key]
            out[key] = FoundLink(from.service, to.service, kind, detail, ((prev?.evidence ?: emptyList()) + evidence).distinct().take(MAX_EVIDENCE))
        }
        for (p in profiles) {
            // HTTP и gRPC по имени: адрес ведёт на сервис с таким именем
            for ((key, group) in p.signals.filter { it.kind == LinkKind.HTTP && it.role == Role.USES }.groupBy { it.key }) {
                val target = byAlias(key, profiles - p) ?: continue
                add(p, target, LinkKind.HTTP, key, group.map { it.evidence })
            }
            // Библиотеки: зависимость на артефакт другого сервиса
            for (s in p.signals.filter { it.kind == LinkKind.LIBRARY }) {
                val artifact = s.key.substringAfter(':')
                val target = (profiles - p).firstOrNull { s.key in it.artifacts } ?: (profiles - p).filter { artifact in it.artifacts }.singleOrNull() ?: continue
                add(p, target, LinkKind.LIBRARY, s.key, listOf(s.evidence))
            }
        }
        // Сообщения, gRPC и спецификации: «использует» в одном сервисе против «обслуживает» в другом
        for (kind in listOf(LinkKind.KAFKA, LinkKind.RABBIT, LinkKind.GRPC, LinkKind.OPENAPI)) {
            val uses = profiles.flatMap { p -> p.signals.filter { it.kind == kind && it.role == Role.USES }.map { p to it } }
            val serves = profiles.flatMap { p -> p.signals.filter { it.kind == kind && it.role == Role.SERVES }.map { p to it } }
            // Одна отправка даёт одну связь: у RabbitMQ совпасть могут и обменник, и ключ маршрутизации
            val used = HashSet<List<Any>>()
            for ((user, u) in uses) for ((server, s) in serves) {
                if (!u.key.equals(s.key, ignoreCase = true)) continue
                if (!used.add(listOf(user.service.id, server.service.id, kind, u.evidence.path, u.evidence.line))) continue
                add(user, server, kind, u.key, listOf(u.evidence, s.evidence))
            }
        }
        return out.values.toList()
    }

    /** Сервис по имени из адреса: точное совпадение, иначе единственный, чьё имя кончается на «-имя» (`spring-petclinic-vets-service`). */
    fun byAlias(name: String, profiles: List<ServiceProfile>): ServiceProfile? {
        val n = name.lowercase()
        profiles.filter { n in it.aliases }.let { if (it.size == 1) return it.single() else if (it.size > 1) return null }
        return profiles.filter { p -> p.aliases.any { it.endsWith("-$n") || n.endsWith("-$it") && it.length >= 4 } }.singleOrNull()
    }

    // ---------- Разбор ----------

    private val BUILD_NAMES = setOf("build.gradle", "build.gradle.kts", "pom.xml")
    private const val MAX_EVIDENCE = 5

    /** Адрес внутри кластера: схема и имя хоста без точек (`http://vets-service/`, `lb://customers-service`). */
    private val URL_HOST = Regex("""\b(?:https?|lb|grpc|ws)://([A-Za-z][\w-]*(?:\.[\w-]+)*\.svc(?:\.cluster\.local)?|[A-Za-z][\w-]*)(?=[:/"'\s`]|$)""")
    private val DISCOVERY = Regex("""\.(?:getInstances|choose)\(\s*"([A-Za-z][\w-]*)"""")
    private val FEIGN = Regex("""@FeignClient\s*\(([^)]*)\)""")
    private fun NAMED_ARG(name: String) = Regex("""\b$name\s*=\s*"([^"]+)"""")
    private val FIRST_STRING = Regex("""^\s*"([^"]+)"""")
    private val STRING = Regex(""""([^"]+)"""")
    private val KAFKA_LISTENER = Regex("""@KafkaListener\s*\(((?:[^()]|\([^()]*\))*)\)""")
    private val KAFKA_SEND = Regex("""\.send\(\s*(?:"([^"]+)"|([A-Z][A-Z0-9_]*)\b)""")
    private val RABBIT_LISTENER = Regex("""@RabbitListener\s*\(((?:[^()]|\((?:[^()]|\([^()]*\))*\))*)\)""")
    private val RABBIT_SEND = Regex("""\b(?:rabbitTemplate|amqpTemplate|template)\s*\.\s*convertAndSend\s*\(([^;]*)\)\s*;?""", RegexOption.IGNORE_CASE)
    private val GRPC_STUB = Regex("""\b(\w+)Grpc\s*\.\s*new(?:Blocking|Future)?Stub\b""")
    private val GRPC_IMPL = Regex("""\b(\w+)Grpc\s*\.\s*\1ImplBase\b|\b(?:extends|:)\s*(\w+)Grpc\.\w+ImplBase\b""")
    private val CONSTANT = Regex("""\b(?:static\s+final\s+String|const\s+val|final\s+static\s+String)\s+([A-Z][A-Z0-9_]*)\s*(?::\s*String)?\s*=\s*"([^"]+)"""")
    private val PLACEHOLDER = Regex("""^\$\{([^}:]+)(?::([^}]*))?}$""")
    private val STREAM_BINDING = Regex("""spring\.cloud\.stream\.bindings\.([\w.-]+)\.destination""")

    private fun isTest(rel: String) = "/src/test/" in "/$rel" || "/src/integrationTest/" in "/$rel" || "/src/testFixtures/" in "/$rel"

    private fun isSpringConfig(rel: String): Boolean {
        val name = rel.substringAfterLast('/')
        return (name.startsWith("application") || name.startsWith("bootstrap")) &&
            (name.endsWith(".yml") || name.endsWith(".yaml") || name.endsWith(".properties"))
    }

    private fun host(raw: String): String? {
        val h = raw.lowercase().let { if (".svc" in it) it.substringBefore('.') else it }
        if (h in IGNORED_HOSTS || h.length < 3) return null
        if ('.' in h) return null
        return h
    }

    private val IGNORED_HOSTS = setOf("localhost", "host", "example", "server", "service", "www", "schemas", "xmlns")

    private fun lineOf(text: String, offset: Int) = text.substring(0, offset).count { it == '\n' } + 1

    private fun constants(text: String): Map<String, String> = CONSTANT.findAll(text).associate { it.groupValues[1] to it.groupValues[2] }

    /** Подстановка `${prop:default}` из конфигурации сервиса; неразрешимое — `null`. */
    private fun resolve(raw: String, config: Map<String, String>, constants: Map<String, String>): String? {
        val v = raw.trim()
        if (v.isEmpty()) return null
        constants[v]?.let { return it }
        val m = PLACEHOLDER.matchEntire(v) ?: return v.takeUnless { '$' in it || '#' in it }
        return config[m.groupValues[1]] ?: m.groups[2]?.value?.takeIf { it.isNotBlank() && '$' !in it }
    }

    private fun topicArgs(args: String, names: List<String>): List<String> {
        for (name in names) {
            val m = Regex("""\b$name\s*=\s*(\{[^}]*}|"[^"]*")""").find(args) ?: continue
            return STRING.findAll(m.groupValues[1]).map { it.groupValues[1] }.toList()
        }
        return FIRST_STRING.find(args)?.let { listOf(it.groupValues[1]) } ?: emptyList()
    }

    private fun splitArgs(s: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        var inString = false
        val cur = StringBuilder()
        for (c in s) {
            if (c == '"') inString = !inString
            if (!inString) {
                if (c == '(' || c == '{' || c == '[') depth++
                if (c == ')' || c == '}' || c == ']') depth--
                if (c == ',' && depth == 0) { out += cur.toString(); cur.clear(); continue }
            }
            cur.append(c)
        }
        if (cur.isNotBlank()) out += cur.toString()
        return out
    }

    fun properties(text: String): Map<String, String> = text.lines().mapNotNull { line ->
        val t = line.trim()
        if (t.isEmpty() || t.startsWith("#") || t.startsWith("!")) return@mapNotNull null
        val i = t.indexOfFirst { it == '=' || it == ':' }.takeIf { it > 0 } ?: return@mapNotNull null
        t.substring(0, i).trim() to t.substring(i + 1).trim()
    }.toMap()

    /** Плоские ключи YAML (`spring.application.name`); документы через `---` разбираются по отдельности. */
    fun flattenYaml(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (doc in text.split(Regex("(?m)^---.*$"))) {
            if (doc.isBlank()) continue
            val node = runCatching { yaml.parseToYamlNode(doc) }.getOrNull() ?: continue
            flatten("", node, out)
        }
        return out
    }

    private fun flatten(prefix: String, node: YamlNode, out: MutableMap<String, String>) {
        when (node) {
            is YamlMap -> node.entries.forEach { (k, v) -> flatten(if (prefix.isEmpty()) k.content else "$prefix.${k.content}", v, out) }
            is YamlList -> node.items.forEachIndexed { i, v -> flatten("$prefix[$i]", v, out) }
            is YamlScalar -> out.putIfAbsent(prefix, node.content)
            is YamlTaggedNode -> flatten(prefix, node.innerNode, out)
            else -> Unit
        }
    }

    private fun isOpenApi(text: String) = Regex("""(?m)^(openapi|swagger)\s*:""").containsMatchIn(text) && Regex("""(?m)^paths\s*:""").containsMatchIn(text)

    private fun openApiTitle(text: String): String? = flattenYaml(text)["info.title"]?.trim()?.takeIf { it.isNotEmpty() }

    /** Спецификацию обслуживает сервис, в контроллерах которого есть её пути. */
    private fun servesSpec(spec: String, texts: List<Pair<dev.tribeknows.engine.code.CodeFile, String>>): Boolean {
        val paths = Regex("""(?m)^  (/[^:\s]*)\s*:""").findAll(spec).map { normalizePath(it.groupValues[1]) }.toSet()
        if (paths.isEmpty()) return false
        val mappings = texts.filter { (f, _) -> f.lang == CodeLang.JAVA || f.lang == CodeLang.KOTLIN }.flatMap { (_, t) ->
            MAPPING.findAll(t).map { normalizePath(it.groupValues[1]) }.toList()
        }.filter { it.length > 1 }
        return mappings.any { m -> paths.any { it == m || it.endsWith(m) } }
    }

    private val MAPPING = Regex("""@(?:Get|Post|Put|Delete|Patch|Request)Mapping\s*\(\s*(?:(?:value|path)\s*=\s*)?\{?\s*"([^"]+)"""")

    private fun normalizePath(p: String) = p.replace(Regex("""\{[^}]*}"""), "{}").trimEnd('/')

    /** Координаты артефактов, которые собирает сервис: Maven `groupId:artifactId`, Gradle `group` и имя проекта. */
    private fun ownArtifacts(root: Path): List<Pair<String?, String>> {
        val out = ArrayList<Pair<String?, String>>()
        val pom = root.resolve("pom.xml")
        if (Files.isRegularFile(pom)) runCatching {
            val doc = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                // Файл чужой: DOCTYPE запрещён, иначе внешние сущности читают локальные файлы и ходят в сеть (XXE)
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                isExpandEntityReferences = false
                setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "")
                setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            }.newDocumentBuilder().parse(pom.toFile())
            val project = doc.documentElement
            fun child(parent: org.w3c.dom.Element, name: String) =
                (0 until parent.childNodes.length).map { parent.childNodes.item(it) }.firstOrNull { it.nodeName == name }?.textContent?.trim()
            val parent = (0 until project.childNodes.length).map { project.childNodes.item(it) }.firstOrNull { it.nodeName == "parent" } as? org.w3c.dom.Element
            val artifact = child(project, "artifactId")
            val group = child(project, "groupId") ?: parent?.let { child(it, "groupId") }
            if (artifact != null) out += group to artifact
        }
        for (name in listOf("build.gradle.kts", "build.gradle")) {
            val file = root.resolve(name)
            if (!Files.isRegularFile(file)) continue
            val text = runCatching { Files.readString(file) }.getOrNull() ?: continue
            val group = Regex("""(?m)^\s*group\s*=\s*["']([^"']+)["']""").find(text)?.groupValues?.get(1)
            val settings = listOf("settings.gradle.kts", "settings.gradle").map { root.resolve(it) }.firstOrNull { Files.isRegularFile(it) }
            val project = settings?.let { s -> runCatching { Files.readString(s) }.getOrNull() }
                ?.let { Regex("""rootProject\.name\s*=\s*["']([^"']+)["']""").find(it)?.groupValues?.get(1) }
                ?: root.fileName?.toString()
            if (project != null) out += group to project
        }
        return out
    }
}
