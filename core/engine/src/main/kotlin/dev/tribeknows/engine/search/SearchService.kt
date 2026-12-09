package dev.tribeknows.engine.search

import dev.tribeknows.engine.EmbeddingService
import dev.tribeknows.engine.index.Analyzers
import dev.tribeknows.engine.index.IndexManager
import dev.tribeknows.engine.index.StoredChunk
import dev.tribeknows.engine.registry.Registry
import dev.tribeknows.engine.registry.RegistryException
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.ScopeKind
import dev.tribeknows.protocol.SearchHit
import dev.tribeknows.protocol.SourceKind
import dev.tribeknows.protocol.SourceLink
import dev.tribeknows.protocol.SymbolKind
import org.slf4j.LoggerFactory

/** Область поиска с весом: результаты своего сервиса важнее общих (FR-5.3). */
data class WeightedScope(val scope: Scope, val weight: Double, val serviceName: String? = null)

data class SearchResult(
    val hits: List<SearchHit>,
    /** Наибольшая косинусная близость среди векторных результатов. */
    val bestSimilarity: Double?,
    val scopes: List<WeightedScope>,
)

/**
 * Гибридный поиск (FR-6.3): в каждой области векторный поиск и BM25 по 30 лучших,
 * объединение рангов RRF с k = 60 и весами областей, склейка соседних фрагментов.
 */
class SearchService(
    private val registry: Registry,
    private val indexes: IndexManager,
    private val embeddings: EmbeddingService,
    /** Вес полнотекстового списка в объединении рангов относительно векторного. */
    private val textWeight: Double = TEXT_WEIGHT,
    /** Связанные сервисы и лучший статус связи с ними (FR-5.3). */
    private val linked: (serviceId: String) -> List<Pair<dev.tribeknows.protocol.Service, dev.tribeknows.protocol.LinkStatus>> = { emptyList() },
    /** Режим «только локальные модели» для области (FR-9.5): тогда запрос не уходит облачной модели эмбеддингов. */
    private val localOnly: (Scope) -> Boolean = { false },
) {
    private val log = LoggerFactory.getLogger(SearchService::class.java)

    /**
     * Области поиска (FR-5.3, FR-5.4). Для сервиса — он сам, общие документы проекта и связанные сервисы
     * с меньшим весом (подтверждённые связи весомее предложенных); [serviceOnly] — без связанных.
     * Для проекта — всё сразу.
     */
    fun scopesFor(projectId: String?, serviceId: String?, explicit: List<Scope> = emptyList(), serviceOnly: Boolean = false): List<WeightedScope> {
        if (explicit.isNotEmpty()) return explicit.map { WeightedScope(it, if (it.kind == ScopeKind.SERVICE) 1.0 else PROJECT_WEIGHT, serviceName(it)) }
        if (serviceId != null) {
            val service = registry.service(serviceId) ?: throw RegistryException("Сервис не найден")
            val own = listOf(
                WeightedScope(Scope.service(service.id), 1.0, service.name),
                WeightedScope(Scope.project(service.projectId), PROJECT_WEIGHT),
            )
            if (serviceOnly) return own
            return own + linked(service.id).sortedBy { it.first.name.lowercase() }.map { (s, status) ->
                WeightedScope(Scope.service(s.id), if (status == dev.tribeknows.protocol.LinkStatus.CONFIRMED) LINKED_WEIGHT else PROPOSED_LINK_WEIGHT, s.name)
            }
        }
        if (projectId != null) {
            registry.project(projectId) ?: throw RegistryException("Проект не найден")
            // Весь проект (FR-5.4): общие документы и все его сервисы
            return listOf(WeightedScope(Scope.project(projectId), 1.0)) +
                registry.services(projectId).map { WeightedScope(Scope.service(it.id), PROJECT_WEIGHT, it.name) }
        }
        return emptyList()
    }

    fun search(query: String, scopes: List<WeightedScope>, limit: Int = 10): SearchResult {
        val existing = scopes.mapNotNull { ws -> indexes.existing(ws.scope)?.let { ws to it } }
        if (existing.isEmpty() || query.isBlank()) return SearchResult(emptyList(), null, scopes)

        val currentModel = embeddings.modelId
        // Индекс мог быть построен облачной моделью до включения режима локальных моделей: тогда только полнотекстовый поиск
        val cloudBlocked = embeddings.isCloud && existing.any { (ws, _) -> localOnly(ws.scope) }
        val needVector = !cloudBlocked && existing.any { (_, idx) -> idx.meta.embeddingModel == currentModel && idx.chunkCount > 0 }
        val queryVector = if (needVector) {
            runCatching { embeddings.current().embedQuery(query) }
                .onFailure { log.warn("Векторный поиск недоступен: {}", it.message) }
                .getOrNull()
        } else null

        val queryTerms = Analyzers.terms(query)
        val identifiers = identifiers(query)

        data class Candidate(val ws: WeightedScope, val chunk: StoredChunk, var score: Double, var vectorRank: Int?, var textRank: Int?, var similarity: Double?)

        val candidates = LinkedHashMap<String, Candidate>()
        var best: Double? = null
        for ((ws, index) in existing) {
            if (queryVector != null && index.meta.embeddingModel == currentModel) {
                index.searchVector(queryVector, CANDIDATES).forEachIndexed { rank, c ->
                    // Lucene отдаёт (1 + cos) / 2 для косинусной близости
                    val sim = 2.0 * c.score - 1.0
                    best = maxOf(best ?: sim, sim)
                    val cand = candidates.getOrPut(c.chunkId) { Candidate(ws, c, 0.0, null, null, null) }
                    cand.score += ws.weight / (RRF_K + rank + 1)
                    cand.vectorRank = rank + 1
                    cand.similarity = sim
                }
            }
            index.searchText(query, CANDIDATES).forEachIndexed { rank, c ->
                val cand = candidates.getOrPut(c.chunkId) { Candidate(ws, c, 0.0, null, null, null) }
                // Совпадение по одному-двум общим словам не должно перебивать точный результат по смыслу:
                // вклад полнотекстового списка растёт с долей совпавших значимых слов запроса
                val coverage = coverage(queryTerms, c.headingPath.joinToString(" ") + " " + c.text, identifiers)
                cand.score += textWeight * coverage * coverage * ws.weight / (RRF_K + rank + 1)
                cand.textRank = rank + 1
            }
        }

        val ranked = candidates.values.sortedByDescending { it.score }.take(limit * 4)
        // Соседние фрагменты одного источника склеиваются: модель получает связный текст
        val used = HashSet<String>()
        val hits = ArrayList<SearchHit>()
        val perSource = HashMap<String, Int>()
        for (cand in ranked) {
            if (cand.chunk.chunkId in used) continue
            // Не больше двух мест на один файл: иначе длинный документ вытесняет остальные источники
            if ((perSource[cand.chunk.sourceId] ?: 0) >= MAX_PER_SOURCE) continue
            // Склеиваются только фрагменты одной страницы, иначе ссылка указала бы не ту страницу
            // Код склеивается только в пределах одного символа: соседний метод — уже другая ссылка
            val run = ranked.filter {
                it.chunk.sourceId == cand.chunk.sourceId && kotlin.math.abs(it.chunk.ordinal - cand.chunk.ordinal) == 1 &&
                    it.chunk.chunkId !in used && it.chunk.page == cand.chunk.page && it.chunk.symbol == cand.chunk.symbol
            }
            val group = (listOf(cand) + run).sortedBy { it.chunk.ordinal }
            group.forEach { used += it.chunk.chunkId }
            perSource.merge(cand.chunk.sourceId, 1, Int::plus)
            val first = group.first().chunk
            val last = group.last().chunk
            hits += SearchHit(
                chunkId = cand.chunk.chunkId,
                scope = cand.ws.scope,
                link = SourceLink(
                    kind = SourceKind.valueOf(first.kind),
                    sourceId = first.sourceId,
                    path = first.path,
                    title = first.title,
                    headingPath = first.headingPath,
                    page = first.page,
                    lineStart = first.lineStart,
                    lineEnd = last.lineEnd ?: first.lineEnd,
                    serviceName = cand.ws.serviceName,
                    symbol = first.symbol,
                    symbolKind = first.symbolKind?.let { runCatching { SymbolKind.valueOf(it) }.getOrNull() },
                ),
                text = group.joinToString("\n\n") { it.chunk.text },
                score = cand.score,
                vectorRank = cand.vectorRank,
                textRank = cand.textRank,
                termCoverage = coverage(queryTerms, group.joinToString(" ") { it.chunk.headingPath.joinToString(" ") + " " + it.chunk.text }, identifiers),
            )
            if (hits.size >= limit) break
        }
        return SearchResult(hits, best, scopes)
    }

    /**
     * Доля значимых слов запроса во фрагменте — по лучшей из морфологий, русской или английской.
     * Точный идентификатор из запроса (`OrderService`, `payments.refund-completed`) во фрагменте — полное совпадение.
     */
    private fun coverage(queryTerms: Set<String>, text: String, identifiers: List<String>): Double {
        if (identifiers.any { text.contains(it, ignoreCase = true) }) return 1.0
        if (queryTerms.isEmpty()) return 0.0
        val t = Analyzers.terms(text)
        return maxOf(fraction(queryTerms.filter { it.startsWith(Analyzers.TEXT_RU) }, t), fraction(queryTerms.filter { it.startsWith(Analyzers.TEXT_EN) }, t))
    }

    /** Похожие на идентификаторы слова запроса: с точкой, подчёркиванием, дефисом между латинскими буквами или «верблюжьим» регистром. */
    private fun identifiers(query: String): List<String> =
        query.split(Regex("[\\s,;:!?()«»\"']+")).map { it.trim('.') }.filter { w ->
            w.length >= 4 && w.any { it in 'a'..'z' || it in 'A'..'Z' } &&
                (w.contains('.') || w.contains('_') || Regex("[a-z][A-Z]").containsMatchIn(w) || Regex("[A-Za-z]-[A-Za-z]").containsMatchIn(w))
        }

    private fun fraction(query: List<String>, chunk: Set<String>): Double =
        if (query.isEmpty()) 0.0 else query.count { it in chunk }.toDouble() / query.size

    private fun serviceName(scope: Scope): String? =
        if (scope.kind == ScopeKind.SERVICE) registry.service(scope.id)?.name else null

    companion object {
        const val RRF_K = 60
        const val CANDIDATES = 30
        const val MAX_PER_SOURCE = 2
        const val PROJECT_WEIGHT = 0.9
        /** Связанный сервис (FR-5.3): ниже своего и общих документов проекта. */
        const val LINKED_WEIGHT = 0.8
        /** Связь найдена в коде, но пользователь её ещё не подтвердил. */
        const val PROPOSED_LINK_WEIGHT = 0.7
        /** Подобран на стенде eval: лучший компромисс для e5-small и e5-base (docs/adr/0007). */
        const val TEXT_WEIGHT = 0.5
    }
}
