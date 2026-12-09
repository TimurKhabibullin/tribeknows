package dev.tribeknows.engine.links

import dev.tribeknows.engine.EventBus
import dev.tribeknows.engine.db.Db
import dev.tribeknows.engine.db.int
import dev.tribeknows.engine.db.long
import dev.tribeknows.engine.db.str
import dev.tribeknows.engine.db.strOrNull
import dev.tribeknows.engine.registry.Registry
import dev.tribeknows.engine.registry.RegistryException
import dev.tribeknows.protocol.CoreEvent
import dev.tribeknows.protocol.CreateLinkRequest
import dev.tribeknows.protocol.LinkEvidence
import dev.tribeknows.protocol.LinkKind
import dev.tribeknows.protocol.LinkStatus
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.ServiceLink
import dev.tribeknows.protocol.TribeJson
import dev.tribeknows.protocol.UpdateLinkRequest
import dev.tribeknows.protocol.YamlLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import org.slf4j.LoggerFactory
import java.sql.ResultSet
import java.util.concurrent.ConcurrentHashMap

/**
 * Связи между сервисами проекта (FR-5.1, FR-5.2): поиск в коде, подтверждение пользователем,
 * хранение в реестре и в `.tribe/service.yaml` сервиса, от которого идёт связь.
 */
class LinkService(
    private val db: Db,
    private val registry: Registry,
    private val events: EventBus,
    private val scope: CoroutineScope? = null,
) {
    private val log = LoggerFactory.getLogger(LinkService::class.java)
    private val pending = ConcurrentHashMap<String, Job>()

    private companion object {
        const val MAX_DETAIL = 200
    }
    private val evidenceSerializer = ListSerializer(LinkEvidence.serializer())

    fun links(projectId: String): List<ServiceLink> =
        db.query("SELECT * FROM service_link WHERE project_id = ?", projectId, map = ::row).mapNotNull { it.resolve() }
            .sortedWith(compareBy({ it.status.ordinal }, { it.fromName.lowercase() }, { it.toName.lowercase() }, { it.kind }))

    fun link(id: String): ServiceLink? = db.queryOne("SELECT * FROM service_link WHERE id = ?", id, map = ::row)?.resolve()

    /** Связи сервиса в обе стороны, кроме отклонённых: по ним расширяется поиск (FR-5.3). */
    fun linked(serviceId: String): List<Pair<Service, LinkStatus>> {
        val service = registry.service(serviceId) ?: return emptyList()
        return links(service.projectId).filter { it.status != LinkStatus.REJECTED && (it.fromServiceId == serviceId || it.toServiceId == serviceId) }
            .groupBy { if (it.fromServiceId == serviceId) it.toServiceId else it.fromServiceId }
            .mapNotNull { (other, ls) ->
                val s = registry.service(other) ?: return@mapNotNull null
                s to if (ls.any { it.status == LinkStatus.CONFIRMED }) LinkStatus.CONFIRMED else LinkStatus.PROPOSED
            }
    }

    /**
     * Поиск связей в коде проекта. Новые связи — «предложенные»; решения пользователя сохраняются:
     * подтверждённая остаётся подтверждённой, отклонённая не предлагается снова. Предложенные,
     * которых в коде больше нет, удаляются.
     */
    fun discover(projectId: String): List<ServiceLink> {
        registry.project(projectId) ?: throw RegistryException("Проект не найден")
        val services = registry.services(projectId)
        importYaml(projectId)
        val profiles = services.mapNotNull { s -> runCatching { LinkExtractor.profile(s, registry.nestedRoots(s)) }.onFailure { log.warn("Связи сервиса {}: {}", s.name, it.message) }.getOrNull() }
        val found = LinkExtractor.match(profiles)
        val now = System.currentTimeMillis()
        db.tx {
            val existing = db.query("SELECT * FROM service_link WHERE project_id = ?", projectId, map = ::row).associateBy { it.key() }
            // Найденная связь, у которой пользователь поправил вид или описание, остаётся при своих доказательствах:
            // та же находка не предлагается снова под старым описанием
            val edited = existing.values.filter { it.manual && it.evidence.isNotEmpty() }.map { listOf(it.from, it.to, encode(it.evidence)) }.toSet()
            val seen = HashSet<List<String>>()
            for (f in found) {
                val key = listOf(f.from.id, f.to.id, f.kind.name, f.detail)
                seen += key
                val old = existing[key]
                if (old == null && listOf(f.from.id, f.to.id, encode(f.evidence)) in edited) continue
                if (old == null) {
                    db.update(
                        "INSERT INTO service_link(id, project_id, from_service, to_service, kind, detail, status, manual, evidence, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?)",
                        Db.newId(), projectId, f.from.id, f.to.id, f.kind, f.detail, LinkStatus.PROPOSED, encode(f.evidence), now,
                    )
                } else {
                    db.update("UPDATE service_link SET evidence = ?, manual = 0, updated_at = ? WHERE id = ?", encode(f.evidence), now, old.id)
                }
            }
            for ((key, old) in existing) {
                if (key !in seen && old.status == LinkStatus.PROPOSED && !old.manual) db.update("DELETE FROM service_link WHERE id = ?", old.id)
            }
        }
        events.emit(CoreEvent.LinksChanged(projectId))
        return links(projectId)
    }

    /** Поиск связей в фоне: после регистрации сервисов, с паузой, чтобы пачка регистраций дала один проход. */
    fun discoverLater(projectId: String, delayMs: Long = 3_000) {
        val s = scope ?: return
        pending.remove(projectId)?.cancel()
        pending[projectId] = s.launch(Dispatchers.IO) {
            delay(delayMs)
            runCatching { discover(projectId) }.onFailure { log.warn("Поиск связей в проекте {}: {}", projectId, it.message) }
            // Только свою запись: следующий вызов мог уже положить новую задачу
            coroutineContext[Job]?.let { pending.remove(projectId, it) }
        }
    }

    /** Ручная связь: сразу подтверждённая (FR-5.2). */
    fun create(r: CreateLinkRequest): ServiceLink {
        val from = registry.service(r.fromServiceId) ?: throw RegistryException("Сервис не найден")
        val to = registry.service(r.toServiceId) ?: throw RegistryException("Сервис не найден")
        if (from.projectId != to.projectId) throw RegistryException("Связывать можно только сервисы одного проекта")
        if (from.id == to.id) throw RegistryException("Сервис не может быть связан сам с собой")
        val detail = r.detail.trim()
        val id = db.queryOne(
            "SELECT id FROM service_link WHERE from_service = ? AND to_service = ? AND kind = ? AND detail = ?",
            from.id, to.id, r.kind, detail,
        ) { it.str("id") }
        if (id != null) {
            db.update("UPDATE service_link SET status = ?, updated_at = ? WHERE id = ?", LinkStatus.CONFIRMED, System.currentTimeMillis(), id)
        } else {
            db.update(
                "INSERT INTO service_link(id, project_id, from_service, to_service, kind, detail, status, manual, evidence, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, 1, NULL, ?)",
                Db.newId(), from.projectId, from.id, to.id, r.kind, detail, LinkStatus.CONFIRMED, System.currentTimeMillis(),
            )
        }
        syncYaml(from)
        events.emit(CoreEvent.LinksChanged(from.projectId))
        return links(from.projectId).first { it.fromServiceId == from.id && it.toServiceId == to.id && it.kind == r.kind && it.detail == detail }
    }

    fun update(id: String, r: UpdateLinkRequest): ServiceLink? {
        val old = link(id) ?: return null
        val kind = r.kind ?: old.kind
        val detail = r.detail?.trim() ?: old.detail
        if (kind != old.kind || detail != old.detail) {
            val clash = db.queryOne(
                "SELECT id FROM service_link WHERE from_service = ? AND to_service = ? AND kind = ? AND detail = ? AND id <> ?",
                old.fromServiceId, old.toServiceId, kind, detail, id,
            ) { it.str("id") }
            if (clash != null) throw RegistryException("Такая связь уже есть")
        }
        val edited = kind != old.kind || detail != old.detail
        // Поправленная связь — решение пользователя: поиск её не удаляет и не предлагает исходную заново
        db.update(
            "UPDATE service_link SET status = ?, kind = ?, detail = ?, manual = CASE WHEN ? = 1 THEN 1 ELSE manual END, updated_at = ? WHERE id = ?",
            r.status ?: old.status, kind, detail, if (edited) 1 else 0, System.currentTimeMillis(), id,
        )
        registry.service(old.fromServiceId)?.let(::syncYaml)
        events.emit(CoreEvent.LinksChanged(old.projectId))
        return link(id)
    }

    fun delete(id: String): ServiceLink? {
        val old = link(id) ?: return null
        db.update("DELETE FROM service_link WHERE id = ?", id)
        registry.service(old.fromServiceId)?.let(::syncYaml)
        events.emit(CoreEvent.LinksChanged(old.projectId))
        return old
    }

    /** Подтверждённые связи из `service.yaml` сервисов проекта попадают в реестр (FR-5.2): так они переживают переустановку. */
    fun importYaml(projectId: String) {
        val services = registry.services(projectId)
        var changed = false
        for (s in services) {
            val yamlLinks = registry.readServiceYaml(java.nio.file.Path.of(s.rootPath))?.links ?: continue
            for (yaml in yamlLinks) {
                val to = services.firstOrNull { it.name.equals(yaml.service, ignoreCase = true) } ?: continue
                if (to.id == s.id) continue
                // Файл из репозитория: описание короткое и без управляющих символов — оно уходит в MCP и в таблицы
                val l = yaml.copy(detail = yaml.detail.filter { !it.isISOControl() }.trim().take(MAX_DETAIL))
                val existing = db.queryOne(
                    "SELECT id, status FROM service_link WHERE from_service = ? AND to_service = ? AND kind = ? AND detail = ?",
                    s.id, to.id, l.kind, l.detail,
                ) { it.str("id") to it.str("status") }
                if (existing == null) {
                    db.update(
                        "INSERT INTO service_link(id, project_id, from_service, to_service, kind, detail, status, manual, evidence, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, 1, NULL, ?)",
                        Db.newId(), projectId, s.id, to.id, l.kind, l.detail, LinkStatus.CONFIRMED, System.currentTimeMillis(),
                    )
                    changed = true
                } else if (existing.second == LinkStatus.PROPOSED.name) {
                    db.update("UPDATE service_link SET status = ? WHERE id = ?", LinkStatus.CONFIRMED, existing.first)
                    changed = true
                }
            }
        }
        if (changed) events.emit(CoreEvent.LinksChanged(projectId))
    }

    /**
     * В `service.yaml` сервиса-источника — его подтверждённые исходящие связи. Записи о сервисах,
     * которых нет в этом реестре, остаются: файл общий, и коллега мог зарегистрировать больше сервисов.
     */
    private fun syncYaml(service: Service) {
        val confirmed = links(service.projectId).filter { it.fromServiceId == service.id && it.status == LinkStatus.CONFIRMED }
            .map { YamlLink(it.toName, it.kind, it.detail) }
        val known = registry.services(service.projectId).map { it.name.lowercase() }.toSet()
        registry.updateServiceYaml(service) { yaml ->
            val foreign = yaml.links.filter { it.service.lowercase() !in known }
            yaml.copy(links = confirmed + foreign)
        }
    }

    // ---------- Строки таблицы ----------

    private class Row(
        val id: String, val projectId: String, val from: String, val to: String, val kind: LinkKind, val detail: String,
        val status: LinkStatus, val manual: Boolean, val evidence: List<LinkEvidence>, val updatedAt: Long,
    ) {
        fun key() = listOf(from, to, kind.name, detail)
    }

    private fun row(rs: ResultSet) = Row(
        rs.str("id"), rs.str("project_id"), rs.str("from_service"), rs.str("to_service"),
        runCatching { LinkKind.valueOf(rs.str("kind")) }.getOrDefault(LinkKind.OTHER), rs.str("detail"),
        LinkStatus.valueOf(rs.str("status")), rs.int("manual") != 0,
        rs.strOrNull("evidence")?.let { runCatching { TribeJson.decodeFromString(evidenceSerializer, it) }.getOrNull() } ?: emptyList(),
        rs.long("updated_at"),
    )

    private fun Row.resolve(): ServiceLink? {
        val f = registry.service(from) ?: return null
        val t = registry.service(to) ?: return null
        return ServiceLink(id, projectId, f.id, f.name, t.id, t.name, kind, detail, status, manual, evidence, updatedAt)
    }

    private fun encode(e: List<LinkEvidence>) = TribeJson.encodeToString(evidenceSerializer, e)
}
