package dev.tribeknows.engine.index

import dev.tribeknows.engine.TribePaths
import dev.tribeknows.protocol.IndexInfo
import dev.tribeknows.protocol.Scope
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.deleteRecursively
import kotlin.io.path.ExperimentalPathApi

/** Открытые индексы областей. Индекс открывается при первом обращении и держится до остановки ядра. */
class IndexManager(private val paths: TribePaths) : AutoCloseable {
    private val log = LoggerFactory.getLogger(IndexManager::class.java)
    private val open = ConcurrentHashMap<Scope, ScopeIndex>()

    fun index(scope: Scope): ScopeIndex = open.computeIfAbsent(scope) { ScopeIndex(paths.indexDir(it)) }

    /** Индекс, если он уже есть на диске; новый не создаётся. */
    fun existing(scope: Scope): ScopeIndex? =
        open[scope] ?: if (Files.isDirectory(paths.indexDir(scope))) index(scope) else null

    fun info(scope: Scope, currentModel: String): IndexInfo {
        val idx = existing(scope)
        val model = idx?.meta?.embeddingModel
        return IndexInfo(
            scope = scope,
            embeddingModel = model,
            dimension = idx?.meta?.dimension,
            chunkCount = idx?.chunkCount ?: 0,
            needsRebuild = model != null && model != currentModel,
        )
    }

    /** Удаляет индекс и все данные области на диске (FR-1.5). */
    @OptIn(ExperimentalPathApi::class)
    fun dropScope(scope: Scope) {
        open.remove(scope)?.close()
        val dir = paths.scopeDir(scope)
        if (Files.exists(dir)) {
            runCatching { dir.deleteRecursively() }.onFailure { log.warn("Не удалось удалить {}: {}", dir, it.message) }
        }
    }

    override fun close() {
        open.values.forEach { runCatching { it.close() } }
        open.clear()
    }
}
