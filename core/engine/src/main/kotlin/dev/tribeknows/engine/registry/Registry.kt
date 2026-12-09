package dev.tribeknows.engine.registry

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import dev.tribeknows.engine.EventBus
import dev.tribeknows.engine.db.Db
import dev.tribeknows.engine.db.int
import dev.tribeknows.engine.db.long
import dev.tribeknows.engine.db.str
import dev.tribeknows.protocol.CoreEvent
import dev.tribeknows.protocol.DiscoverResponse
import dev.tribeknows.protocol.ModuleCandidate
import dev.tribeknows.protocol.Project
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.ServiceKind
import dev.tribeknows.protocol.ServiceYaml
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.sql.ResultSet

class RegistryException(message: String) : RuntimeException(message)

/** Проекты и сервисы (FR-1.1–1.3). */
class Registry(private val db: Db, private val events: EventBus) {
    private val log = LoggerFactory.getLogger(Registry::class.java)
    private val yaml = Yaml(configuration = YamlConfiguration(strictMode = false, encodeDefaults = false))

    // ---------- Проекты ----------

    fun projects(): List<Project> = db.query("SELECT * FROM project", map = ::project).sortedBy { it.name.lowercase() }

    fun project(id: String): Project? = db.queryOne("SELECT * FROM project WHERE id = ?", id, map = ::project)

    /** Сравнение без учёта регистра в Kotlin: NOCASE в SQLite работает только для латиницы. */
    fun projectByName(name: String): Project? = projects().firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }

    /** Проект по идентификатору или имени — так удобнее внешним агентам через MCP. */
    fun findProject(idOrName: String): Project? = project(idOrName) ?: projectByName(idOrName)

    fun createProject(name: String): Project {
        val clean = validName(name)
        if (projectByName(clean) != null) throw RegistryException("Проект «$clean» уже существует")
        val p = Project(Db.newId(), clean, System.currentTimeMillis())
        db.update("INSERT INTO project(id, name, created_at) VALUES (?, ?, ?)", p.id, p.name, p.createdAt)
        events.emit(CoreEvent.RegistryChanged)
        return p
    }

    fun renameProject(id: String, name: String): Project {
        val clean = validName(name)
        val existing = project(id) ?: throw RegistryException("Проект не найден")
        projectByName(clean)?.let { if (it.id != id) throw RegistryException("Проект «$clean» уже существует") }
        db.update("UPDATE project SET name = ? WHERE id = ?", clean, id)
        events.emit(CoreEvent.RegistryChanged)
        return existing.copy(name = clean)
    }

    /** Удаляет запись; индексы и копии документов удаляет вызывающий (FR-1.5). */
    fun deleteProject(id: String): List<Service> {
        val services = services(id)
        db.update("DELETE FROM project WHERE id = ?", id)
        events.emit(CoreEvent.RegistryChanged)
        return services
    }

    // ---------- Сервисы ----------

    fun services(projectId: String? = null): List<Service> =
        (if (projectId == null) db.query("SELECT * FROM service", map = ::service)
        else db.query("SELECT * FROM service WHERE project_id = ?", projectId, map = ::service)).sortedBy { it.name.lowercase() }

    fun service(id: String): Service? = db.queryOne("SELECT * FROM service WHERE id = ?", id, map = ::service)

    fun findService(idOrName: String, projectId: String? = null): Service? =
        service(idOrName) ?: services(projectId).firstOrNull { it.name.equals(idOrName.trim(), ignoreCase = true) }

    fun serviceByRoot(root: Path): Service? =
        db.queryOne("SELECT * FROM service WHERE root_path = ?", normalize(root).toString(), map = ::service)

    /** Вызывается после регистрации сервиса: ядро запускает индексацию его кода. */
    @Volatile
    var onServiceCreated: ((Service) -> Unit)? = null

    fun createService(
        projectId: String,
        name: String,
        rootPath: String,
        kind: ServiceKind,
        writeServiceYaml: Boolean = true,
        id: String? = null,
    ): Service {
        val project = project(projectId) ?: throw RegistryException("Проект не найден")
        val root = normalize(Path.of(rootPath))
        if (!Files.isDirectory(root)) throw RegistryException("Папка не найдена: $root")
        serviceByRoot(root)?.let { throw RegistryException("Папка уже зарегистрирована как сервис «${it.name}»") }
        val clean = validName(name)
        if (services(projectId).any { it.name.equals(clean, ignoreCase = true) }) {
            throw RegistryException("В проекте «${project.name}» уже есть сервис «$clean»")
        }
        val s = Service(id?.takeIf { service(it) == null } ?: Db.newId(), projectId, clean, root.toString(), kind, System.currentTimeMillis())
        db.update(
            "INSERT INTO service(id, project_id, name, root_path, kind, created_at) VALUES (?, ?, ?, ?, ?, ?)",
            s.id, s.projectId, s.name, s.rootPath, s.kind, s.createdAt,
        )
        if (writeServiceYaml) {
            runCatching { writeServiceYaml(root, ServiceYaml(s.name, project.name, s.id)) }
                .onFailure { log.warn("Не удалось записать service.yaml в {}: {}", root, it.message) }
        }
        events.emit(CoreEvent.RegistryChanged)
        onServiceCreated?.invoke(s)
        return s
    }

    fun deleteService(id: String): Service? {
        val s = service(id) ?: return null
        db.update("DELETE FROM service WHERE id = ?", id)
        events.emit(CoreEvent.RegistryChanged)
        return s
    }

    /** Корни других сервисов внутри папки сервиса: модули, зарегистрированные отдельно, со своим индексом. */
    fun nestedRoots(service: Service): Set<Path> {
        val root = Path.of(service.rootPath)
        return services().filter { it.id != service.id }.map { Path.of(it.rootPath) }.filter { it != root && it.startsWith(root) }.toSet()
    }

    /** Сервисы, в папке которых лежит [service]: им нужно убрать или вернуть его файлы. */
    fun enclosing(service: Service): List<Service> {
        val root = Path.of(service.rootPath)
        return services().filter { it.id != service.id && root != Path.of(it.rootPath) && root.startsWith(Path.of(it.rootPath)) }
    }

    /** Сервис, которому принадлежит путь: самый глубокий корень, содержащий его (FR-8.2). */
    fun resolveService(path: Path): Service? {
        val target = normalize(path)
        return services().filter { target.startsWith(Path.of(it.rootPath)) }.maxByOrNull { it.rootPath.length }
    }

    // ---------- Автоопределение ----------

    fun discover(path: Path): DiscoverResponse {
        val root = normalize(path)
        if (!Files.isDirectory(root)) throw RegistryException("Папка не найдена: $root")
        val serviceYaml = readServiceYaml(root)
        val modules = BuildModules.find(root).map { (name, dir) ->
            ModuleCandidate(name, dir.toString(), serviceByRoot(dir))
        }
        return DiscoverResponse(
            rootPath = root.toString(),
            suggestedName = serviceYaml?.name ?: root.fileName?.toString() ?: "service",
            serviceYaml = serviceYaml,
            registered = serviceByRoot(root),
            modules = modules,
        )
    }

    /**
     * Регистрирует сервис по `.tribe/service.yaml`, если он ещё не известен (FR-1.2).
     * Проект создаётся по имени из файла, если его нет.
     */
    fun autoRegister(root: Path): Service? {
        val dir = normalize(root)
        serviceByRoot(dir)?.let { return it }
        val yamlData = readServiceYaml(dir) ?: return null
        val project = projectByName(yamlData.project) ?: createProject(yamlData.project)
        val name = yamlData.name.takeIf { n -> services(project.id).none { it.name.equals(n, true) } }
            ?: "${yamlData.name}-${dir.fileName}"
        log.info("Сервис «{}» подхвачен из {}", name, dir)
        val created = createService(project.id, name, dir.toString(), kindOf(dir), writeServiceYaml = false, id = yamlData.id)
        if (yamlData.keepNotesInGit) db.update("UPDATE service SET keep_notes_in_git = 1 WHERE id = ?", created.id)
        return service(created.id)
    }

    private fun kindOf(dir: Path): ServiceKind =
        if (Files.isDirectory(dir.resolve(".git"))) ServiceKind.REPOSITORY else ServiceKind.MODULE

    fun readServiceYaml(root: Path): ServiceYaml? {
        val file = root.resolve(".tribe").resolve("service.yaml")
        if (!Files.isRegularFile(file)) return null
        return runCatching { yaml.decodeFromString(ServiceYaml.serializer(), Files.readString(file)) }
            .onFailure { log.warn("Не удалось прочитать {}: {}", file, it.message) }
            .getOrNull()
    }

    /** Переписывает `.tribe/service.yaml`, если он есть: например, чтобы сохранить подтверждённые связи (FR-5.2). */
    fun updateServiceYaml(service: Service, transform: (ServiceYaml) -> ServiceYaml): Boolean {
        val root = Path.of(service.rootPath)
        val current = readServiceYaml(root) ?: return false
        val next = transform(current)
        if (next == current) return true
        return runCatching { writeServiceYaml(root, next) }
            .onFailure { log.warn("Не удалось обновить service.yaml в {}: {}", root, it.message) }
            .isSuccess
    }

    private fun writeServiceYaml(root: Path, data: ServiceYaml) {
        val dir = root.resolve(".tribe")
        Files.createDirectories(dir)
        Files.writeString(
            dir.resolve("service.yaml"),
            "# Описание сервиса для TribeKnows. Файл можно хранить в git.\n" + yaml.encodeToString(ServiceYaml.serializer(), data),
        )
        if (!data.keepNotesInGit) GitExclude.ensureExcluded(root, ".tribe/")
    }

    // ---------- Настройки проекта и сервиса ----------

    /** Режим «только локальные модели» (FR-9.5). */
    fun setLocalOnly(projectId: String, localOnly: Boolean): Project {
        project(projectId) ?: throw RegistryException("Проект не найден")
        db.update("UPDATE project SET local_only = ? WHERE id = ?", localOnly, projectId)
        events.emit(CoreEvent.RegistryChanged)
        return project(projectId)!!
    }

    /** Область относится к проекту в режиме «только локальные модели». */
    fun isLocalOnly(scope: dev.tribeknows.protocol.Scope): Boolean = when (scope.kind) {
        dev.tribeknows.protocol.ScopeKind.PROJECT -> project(scope.id)?.localOnly == true
        dev.tribeknows.protocol.ScopeKind.SERVICE -> projectOf(scope.id)?.localOnly == true
    }

    /** Проект области поиска или сервиса: для проверки режима «только локальные модели». */
    fun projectOf(serviceId: String): Project? = service(serviceId)?.let { project(it.projectId) }

    /**
     * «Хранить заметки в git» (FR-3.8): включение убирает `.tribe/` из `.git/info/exclude`,
     * выключение возвращает исключение. Уже закоммиченные файлы не трогаются.
     */
    fun setKeepNotesInGit(serviceId: String, keep: Boolean): Service {
        val s = service(serviceId) ?: throw RegistryException("Сервис не найден")
        db.update("UPDATE service SET keep_notes_in_git = ? WHERE id = ?", keep, serviceId)
        val root = Path.of(s.rootPath)
        if (keep) GitExclude.remove(root, ".tribe/") else GitExclude.ensureExcluded(root, ".tribe/")
        val yamlData = readServiceYaml(root)
        if (yamlData != null) {
            runCatching { writeServiceYaml(root, yamlData.copy(keepNotesInGit = keep)) }
                .onFailure { log.warn("Не удалось обновить service.yaml в {}: {}", root, it.message) }
        }
        events.emit(CoreEvent.RegistryChanged)
        return service(serviceId)!!
    }

    /** Перед записью заметок: `.tribe/` исключается из git, если пользователь не решил иначе. */
    fun ensureNotesDir(service: Service): Path {
        val dir = Path.of(service.rootPath).resolve(".tribe")
        Files.createDirectories(dir)
        if (!service.keepNotesInGit) GitExclude.ensureExcluded(Path.of(service.rootPath), ".tribe/")
        return dir
    }

    // ---------- Вспомогательное ----------

    private fun validName(name: String): String {
        val clean = name.trim()
        if (clean.isEmpty()) throw RegistryException("Имя не может быть пустым")
        if (clean.length > 100) throw RegistryException("Имя длиннее 100 символов")
        return clean
    }

    private fun project(rs: ResultSet) = Project(rs.str("id"), rs.str("name"), rs.long("created_at"), rs.int("local_only") != 0)

    private fun service(rs: ResultSet) = Service(
        id = rs.str("id"),
        projectId = rs.str("project_id"),
        name = rs.str("name"),
        rootPath = rs.str("root_path"),
        kind = ServiceKind.valueOf(rs.str("kind")),
        createdAt = rs.long("created_at"),
        keepNotesInGit = rs.int("keep_notes_in_git") != 0,
    )

    companion object {
        /**
         * Канонический путь: ссылки раскрываются у самого глубокого существующего предка
         * (на macOS /var — ссылка на /private/var), а несуществующий остаток дописывается как есть.
         */
        fun normalize(path: Path): Path {
            val abs = path.toAbsolutePath().normalize()
            var existing: Path? = abs
            while (existing != null && !java.nio.file.Files.exists(existing)) existing = existing.parent
            if (existing == null) return abs
            val real = runCatching { existing.toRealPath() }.getOrElse { return abs }
            return real.resolve(existing.relativize(abs)).normalize()
        }
    }
}
