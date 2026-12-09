package dev.tribeknows.engine

import dev.tribeknows.engine.analysis.ServiceAnalyzer
import dev.tribeknows.engine.code.CodeIndexer
import dev.tribeknows.engine.code.FileStateStore
import dev.tribeknows.engine.db.Db
import dev.tribeknows.engine.history.HistoryStore
import dev.tribeknows.engine.index.IndexManager
import dev.tribeknows.engine.ingest.Ingestion
import dev.tribeknows.engine.ingest.SourceStore
import dev.tribeknows.engine.registry.Registry
import dev.tribeknows.engine.search.SearchService
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.llm.embed.EmbeddingProvider
import dev.tribeknows.protocol.EmbeddingSettings
import dev.tribeknows.protocol.IndexInfo
import dev.tribeknows.protocol.Project
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.Service
import kotlinx.coroutines.CoroutineScope

/**
 * Ядро без транспорта: все сервисы и их связи. HTTP API и MCP — тонкие адаптеры над ним.
 */
class Engine(
    val paths: TribePaths,
    gateway: LlmGateway,
    val secrets: SecretStore,
    scope: CoroutineScope,
    embeddingFactory: ((EmbeddingSettings, String?) -> EmbeddingProvider)? = null,
    /** Индексировать код сервисов автоматически: при регистрации и при старте ядра (FR-4.3). */
    private val autoIndexCode: Boolean = true,
) : AutoCloseable {
    val events = EventBus()
    val settings = SettingsStore(paths)
    private val db = Db(paths.registryDb)
    val registry = Registry(db, events)
    val sources = SourceStore(db)
    val history = HistoryStore(db)
    val indexes = IndexManager(paths)
    val embeddings = if (embeddingFactory != null) EmbeddingService(settings, secrets, paths, events, embeddingFactory)
    else EmbeddingService(settings, secrets, paths, events)
    val ingestion = Ingestion(paths, sources, registry, indexes, embeddings, events, scope)
    val fileStates = FileStateStore(db)
    val code = CodeIndexer(registry, fileStates, indexes, embeddings, events, sources, ingestion)
    val links = dev.tribeknows.engine.links.LinkService(db, registry, events, scope)
    val search = SearchService(registry, indexes, embeddings, linked = links::linked) { scope ->
        if (scope.kind == dev.tribeknows.protocol.ScopeKind.PROJECT) isLocalOnly(scope.id, null) else isLocalOnly(null, scope.id)
    }
    val chat = ChatService(settings, secrets, gateway, search, history, localOnly = ::isLocalOnly)
    val analyzer = ServiceAnalyzer(registry, settings, secrets, gateway, history, code, events, sources, ingestion)
    val codegen = dev.tribeknows.engine.generate.CodeGenService(registry, settings, secrets, gateway, history, search, ::isLocalOnly)

    /** Чат с агентом: вопрос — [chat], просьба изменить код — агент (FR-11). */
    val agent = dev.tribeknows.engine.agent.AgentService(registry, settings, secrets, gateway, chat, search, history, links::linked, ::isLocalOnly)

    init {
        paths.ensureDirs()
        ingestion.resumeUnfinished()
        if (autoIndexCode) {
            // Новый сервис: индекс кода и поиск связей с остальными сервисами проекта (FR-5.1)
            registry.onServiceCreated = {
                code.sync(it.id)
                // Модуль внутри уже зарегистрированного сервиса: тот убирает его файлы из своего индекса
                registry.enclosing(it).forEach { outer -> code.sync(outer.id) }
                links.discoverLater(it.projectId)
            }
            // Сверка с диском: правки, сделанные пока ядро не работало, доиндексируются
            registry.services().forEach { code.sync(it.id) }
            // Связи сверяются с кодом при каждом старте: решения пользователя сохраняются (FR-5.1)
            registry.projects().forEach { links.discoverLater(it.id) }
        }
    }

    /** Режим «только локальные модели» для проекта или проекта сервиса (FR-9.5). */
    fun isLocalOnly(projectId: String?, serviceId: String?): Boolean {
        val project = projectId?.let { registry.project(it) } ?: serviceId?.let { registry.projectOf(it) }
        return project?.localOnly == true
    }

    /** Пересборка индексов новой моделью эмбеддингов (FR-4.4): документы и код. */
    fun rebuild(scopes: Collection<Scope>): List<dev.tribeknows.protocol.Job> {
        val docJobs = ingestion.rebuild(scopes)
        val codeJobs = scopes.filter { it.kind == dev.tribeknows.protocol.ScopeKind.SERVICE && registry.service(it.id) != null }.mapNotNull {
            fileStates.deleteService(it.id)
            code.sync(it.id)
        }
        return docJobs + codeJobs
    }

    val isBusy: Boolean get() = ingestion.isBusy

    /** Удаляет проект с его сервисами, индексами, копиями документов и историей (FR-1.5). Заметки в репозиториях не трогаются. */
    fun deleteProject(id: String): Project? {
        val project = registry.project(id) ?: return null
        val services = registry.deleteProject(id)
        services.forEach { ingestion.dropScope(Scope.service(it.id)) }
        ingestion.dropScope(Scope.project(id))
        history.deleteProjectChats(id)
        return project
    }

    fun deleteService(id: String): Service? {
        val outer = registry.service(id)?.let { registry.enclosing(it) }.orEmpty()
        val service = registry.deleteService(id) ?: return null
        ingestion.dropScope(Scope.service(id))
        // Файлы удалённого модуля снова принадлежат сервису, в папке которого он лежит
        if (autoIndexCode) outer.forEach { code.sync(it.id) }
        links.discoverLater(service.projectId)
        return service
    }

    /** Все области реестра с состоянием индексов. */
    fun indexInfo(): List<IndexInfo> {
        val model = embeddings.modelId
        val scopes = registry.projects().map { Scope.project(it.id) } + registry.services().map { Scope.service(it.id) }
        return scopes.map { indexes.info(it, model) }
    }

    override fun close() {
        indexes.close()
        embeddings.close()
        db.close()
    }
}
