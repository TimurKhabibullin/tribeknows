package dev.tribeknows.engine.index

import org.apache.lucene.document.Document
import org.apache.lucene.document.Field
import org.apache.lucene.document.IntField
import org.apache.lucene.document.KnnFloatVectorField
import org.apache.lucene.document.StoredField
import org.apache.lucene.document.StringField
import org.apache.lucene.document.TextField
import org.apache.lucene.index.DirectoryReader
import org.apache.lucene.index.IndexWriter
import org.apache.lucene.index.IndexWriterConfig
import org.apache.lucene.index.Term
import org.apache.lucene.index.VectorSimilarityFunction
import org.apache.lucene.search.BooleanClause
import org.apache.lucene.search.BooleanQuery
import org.apache.lucene.search.IndexSearcher
import org.apache.lucene.search.KnnFloatVectorQuery
import org.apache.lucene.search.Query
import org.apache.lucene.search.SearcherManager
import org.apache.lucene.search.TermQuery
import org.apache.lucene.store.FSDirectory
import org.apache.lucene.util.QueryBuilder
import java.nio.file.Files
import java.nio.file.Path

/** Фрагмент для записи в индекс. */
data class IndexedChunk(
    val chunkId: String,
    val sourceId: String,
    val kind: String,
    val title: String,
    val path: String,
    val headingPath: List<String>,
    val page: Int?,
    val lineStart: Int?,
    val lineEnd: Int?,
    val ordinal: Int,
    /** Текст для показа и для модели. */
    val text: String,
    /** Текст для полнотекстового поиска: с заголовками раздела. */
    val searchText: String,
    val vector: FloatArray,
    /** Для кода: `OrderService.create` и тип символа. */
    val symbol: String? = null,
    val symbolKind: String? = null,
)

/** Найденный фрагмент. [score] — косинусная близость для векторного поиска, BM25 — для текстового. */
data class StoredChunk(
    val chunkId: String,
    val sourceId: String,
    val kind: String,
    val title: String,
    val path: String,
    val headingPath: List<String>,
    val page: Int?,
    val lineStart: Int?,
    val lineEnd: Int?,
    val ordinal: Int,
    val text: String,
    val score: Float,
    val symbol: String? = null,
    val symbolKind: String? = null,
)

data class IndexMeta(val embeddingModel: String?, val dimension: Int?)

/**
 * Индекс одной области (проекта или сервиса). Писатель один на процесс —
 * это требование Lucene, поэтому все обращения идут через [IndexManager].
 */
class ScopeIndex(dir: Path) : AutoCloseable {
    private val directory = FSDirectory.open(dir.also { Files.createDirectories(it) })
    private val writer = IndexWriter(
        directory,
        IndexWriterConfig(Analyzers.forIndex()).setCodec(TribeCodec()).setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND),
    )
    private val searchers = SearcherManager(writer, null)

    @Volatile
    var meta: IndexMeta = readMeta()
        private set

    private fun readMeta(): IndexMeta {
        val data = writer.liveCommitData?.associate { it.key to it.value }.orEmpty()
        return IndexMeta(data[META_MODEL], data[META_DIM]?.toIntOrNull())
    }

    val chunkCount: Int get() = withSearcher { it.indexReader.numDocs() }

    /** Заменяет все фрагменты источника за одну фиксацию: поиск не видит промежуточного состояния. */
    @Synchronized
    fun replaceSource(sourceId: String, chunks: List<IndexedChunk>, embeddingModel: String, dimension: Int) {
        check(meta.embeddingModel == null || meta.embeddingModel == embeddingModel) {
            "Индекс построен моделью ${meta.embeddingModel}, а запись идёт моделью $embeddingModel"
        }
        writer.deleteDocuments(Term(F_SOURCE, sourceId))
        writer.addDocuments(chunks.map(::toDocument))
        commit(embeddingModel, dimension)
    }

    /**
     * Пакетная запись: замена фрагментов нескольких источников и удаление других за одну фиксацию.
     * Фиксация Lucene дорогая (сброс на диск), поэтому код сервиса пишется пачками, а не по файлу.
     */
    @Synchronized
    fun replaceSources(chunks: Map<String, List<IndexedChunk>>, deleted: Collection<String>, embeddingModel: String, dimension: Int) {
        check(meta.embeddingModel == null || meta.embeddingModel == embeddingModel) {
            "Индекс построен моделью ${meta.embeddingModel}, а запись идёт моделью $embeddingModel"
        }
        for (id in deleted) writer.deleteDocuments(Term(F_SOURCE, id))
        for ((id, list) in chunks) {
            writer.deleteDocuments(Term(F_SOURCE, id))
            writer.addDocuments(list.map(::toDocument))
        }
        val hasVectors = meta.embeddingModel != null || chunks.values.any { it.isNotEmpty() }
        commit(if (hasVectors) embeddingModel else meta.embeddingModel, if (hasVectors) dimension else meta.dimension)
    }

    @Synchronized
    fun deleteSource(sourceId: String) {
        writer.deleteDocuments(Term(F_SOURCE, sourceId))
        commit(meta.embeddingModel, meta.dimension)
    }

    /** Удаляет все фрагменты вида [kind] (например, весь код сервиса перед полной переиндексацией). */
    @Synchronized
    fun deleteKind(kind: String) {
        writer.deleteDocuments(Term(F_KIND, kind))
        commit(meta.embeddingModel, meta.dimension)
    }

    /** Очищает индекс перед пересборкой другой моделью (FR-4.4). */
    @Synchronized
    fun clear() {
        writer.deleteAll()
        commit(null, null)
    }

    private fun commit(model: String?, dim: Int?) {
        val data = buildMap {
            put(META_SCHEMA, SCHEMA_VERSION.toString())
            model?.let { put(META_MODEL, it) }
            dim?.let { put(META_DIM, it.toString()) }
        }
        writer.setLiveCommitData(data.entries)
        writer.commit()
        searchers.maybeRefreshBlocking()
        meta = IndexMeta(model, dim)
    }

    fun searchVector(vector: FloatArray, k: Int): List<StoredChunk> {
        if (meta.dimension != vector.size) return emptyList()
        return withSearcher { s ->
            if (s.indexReader.numDocs() == 0) return@withSearcher emptyList()
            s.search(KnnFloatVectorQuery(F_VECTOR, vector, k), k).scoreDocs.map { read(s, it.doc, it.score) }
        }
    }

    fun searchText(query: String, k: Int): List<StoredChunk> {
        val q = textQuery(query) ?: return emptyList()
        return withSearcher { s -> s.search(q, k).scoreDocs.map { read(s, it.doc, it.score) } }
    }

    /** Соседние фрагменты того же источника — для склейки контекста. */
    fun neighbours(sourceId: String, ordinals: Collection<Int>): List<StoredChunk> {
        if (ordinals.isEmpty()) return emptyList()
        return withSearcher { s ->
            val q = BooleanQuery.Builder()
                .add(TermQuery(Term(F_SOURCE, sourceId)), BooleanClause.Occur.FILTER)
                .add(IntField.newSetQuery(F_ORDINAL, *ordinals.toIntArray()), BooleanClause.Occur.FILTER)
                .build()
            s.search(q, ordinals.size).scoreDocs.map { read(s, it.doc, 0f) }
        }
    }

    private fun textQuery(text: String): Query? {
        val builder = BooleanQuery.Builder()
        var any = false
        for (field in Analyzers.SEARCH_FIELDS) {
            val q = QueryBuilder(Analyzers.forQuery(field)).createBooleanQuery(field, text, BooleanClause.Occur.SHOULD) ?: continue
            builder.add(q, BooleanClause.Occur.SHOULD)
            any = true
        }
        return if (any) builder.build() else null
    }

    private fun toDocument(c: IndexedChunk) = Document().apply {
        add(StringField(F_CHUNK, c.chunkId, Field.Store.YES))
        add(StringField(F_SOURCE, c.sourceId, Field.Store.YES))
        add(StringField(F_KIND, c.kind, Field.Store.YES))
        c.symbol?.let { add(StoredField(F_SYMBOL, it)) }
        c.symbolKind?.let { add(StringField(F_SYMBOL_KIND, it, Field.Store.YES)) }
        add(StoredField(F_TITLE, c.title))
        add(StoredField(F_PATH, c.path))
        add(StoredField(F_HEADINGS, c.headingPath.joinToString(HEADING_SEPARATOR)))
        c.page?.let { add(StoredField(F_PAGE, it)) }
        c.lineStart?.let { add(StoredField(F_LINE_START, it)) }
        c.lineEnd?.let { add(StoredField(F_LINE_END, it)) }
        add(IntField(F_ORDINAL, c.ordinal, Field.Store.YES))
        add(StoredField(F_TEXT, c.text))
        for (field in Analyzers.SEARCH_FIELDS) add(TextField(field, c.searchText, Field.Store.NO))
        add(KnnFloatVectorField(F_VECTOR, c.vector, VectorSimilarityFunction.COSINE))
    }

    private fun read(s: IndexSearcher, doc: Int, score: Float): StoredChunk {
        val d = s.storedFields().document(doc)
        return StoredChunk(
            chunkId = d.get(F_CHUNK),
            sourceId = d.get(F_SOURCE),
            kind = d.get(F_KIND),
            title = d.get(F_TITLE),
            path = d.get(F_PATH),
            headingPath = d.get(F_HEADINGS).orEmpty().split(HEADING_SEPARATOR).filter { it.isNotEmpty() },
            page = d.getField(F_PAGE)?.numericValue()?.toInt(),
            lineStart = d.getField(F_LINE_START)?.numericValue()?.toInt(),
            lineEnd = d.getField(F_LINE_END)?.numericValue()?.toInt(),
            ordinal = d.getField(F_ORDINAL)?.numericValue()?.toInt() ?: 0,
            text = d.get(F_TEXT),
            score = score,
            symbol = d.get(F_SYMBOL),
            symbolKind = d.get(F_SYMBOL_KIND),
        )
    }

    private inline fun <T> withSearcher(block: (IndexSearcher) -> T): T {
        val s = searchers.acquire()
        try {
            return block(s)
        } finally {
            searchers.release(s)
        }
    }

    override fun close() {
        searchers.close()
        writer.close()
        directory.close()
    }

    companion object {
        /** 2 — поле `kind` индексируется (фильтр по виду), добавлены `symbol` и `symbol_kind`. */
        const val SCHEMA_VERSION = 2
        const val META_SCHEMA = "tribe.schema"
        const val META_MODEL = "tribe.embedding.model"
        const val META_DIM = "tribe.embedding.dim"
        private const val HEADING_SEPARATOR = "\u001F"

        const val F_CHUNK = "chunk_id"
        const val F_SOURCE = "source_id"
        const val F_KIND = "kind"
        const val F_TITLE = "title"
        const val F_PATH = "path"
        const val F_HEADINGS = "heading_path"
        const val F_PAGE = "page"
        const val F_LINE_START = "line_start"
        const val F_LINE_END = "line_end"
        const val F_ORDINAL = "ordinal"
        const val F_TEXT = "text"
        const val F_VECTOR = "vector"
        const val F_SYMBOL = "symbol"
        const val F_SYMBOL_KIND = "symbol_kind"
    }
}
