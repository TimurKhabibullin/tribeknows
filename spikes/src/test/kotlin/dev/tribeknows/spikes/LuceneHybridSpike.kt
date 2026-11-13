package dev.tribeknows.spikes

import org.apache.lucene.analysis.ru.RussianAnalyzer
import org.apache.lucene.document.Document
import org.apache.lucene.document.Field
import org.apache.lucene.document.KnnFloatVectorField
import org.apache.lucene.document.StringField
import org.apache.lucene.document.TextField
import org.apache.lucene.index.DirectoryReader
import org.apache.lucene.index.IndexWriter
import org.apache.lucene.index.IndexWriterConfig
import org.apache.lucene.index.VectorSimilarityFunction
import org.apache.lucene.queryparser.classic.QueryParser
import org.apache.lucene.search.IndexSearcher
import org.apache.lucene.search.KnnFloatVectorQuery
import org.apache.lucene.store.FSDirectory
import java.nio.file.Files
import java.util.Random
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Риск: Lucene по умолчанию не принимает векторы длиннее 1024 измерений,
 * а text-embedding-3-large и gemini-embedding дают 3072.
 */
class LuceneHybridSpike {
    private val dims = 3072
    private val random = Random(42)

    private fun vector(seed: FloatArray? = null, noise: Float = 1f): FloatArray {
        // Шум нормируется на размерность: при noise = 0.3 вектор остаётся близок к исходному
        val scale = noise / sqrt(dims.toFloat())
        val v = FloatArray(dims) { (seed?.get(it) ?: 0f) + scale * random.nextGaussian().toFloat() }
        val norm = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
        return FloatArray(dims) { v[it] / norm }
    }

    @Test
    fun `default codec rejects 3072 dimensions`() {
        val dir = FSDirectory.open(Files.createTempDirectory("tribe-lucene-default"))
        IndexWriter(dir, IndexWriterConfig(RussianAnalyzer())).use { writer ->
            val doc = Document().apply { add(KnnFloatVectorField("vector", vector(), VectorSimilarityFunction.COSINE)) }
            val e = assertFailsWith<IllegalArgumentException> { writer.addDocument(doc) }
            println("[lucene] стандартный кодек: ${e.message}")
        }
    }

    @Test
    fun `custom codec gives hybrid search over 3072 dimensions`() {
        val path = Files.createTempDirectory("tribe-lucene")
        val topic = vector()
        val docCount = 3000

        var started = System.nanoTime()
        FSDirectory.open(path).use { dir ->
            IndexWriter(dir, IndexWriterConfig(RussianAnalyzer()).setCodec(TribeCodec())).use { writer ->
                fun add(id: String, text: String, v: FloatArray) = writer.addDocument(Document().apply {
                    add(StringField("chunk_id", id, Field.Store.YES))
                    add(TextField("text", text, Field.Store.NO))
                    add(KnnFloatVectorField("vector", v, VectorSimilarityFunction.COSINE))
                })
                repeat(docCount) { add("noise-$it", "служебный текст номер $it про доставку и склад", vector()) }
                // Найдётся обоими способами
                add("both", "Возврат платежей выполняется через платёжный шлюз", vector(topic, noise = 0.3f))
                // Только по смыслу: слов запроса в тексте нет
                add("vector-only", "Деньги клиенту отправляет отдельный модуль", vector(topic, noise = 0.3f))
                // Только по словам: вектор случайный
                add("text-only", "Таблица платежа и статусы возврата", vector())
            }
        }
        val indexMs = (System.nanoTime() - started) / 1_000_000
        val sizeMb = Files.walk(path).filter { Files.isRegularFile(it) }.mapToLong { Files.size(it) }.sum() / 1e6

        // Открываем заново с диска: проверяется, что кодек находится по имени через SPI
        FSDirectory.open(path).use { dir ->
            DirectoryReader.open(dir).use { reader ->
                val searcher = IndexSearcher(reader)
                assertEquals(docCount + 3, reader.numDocs())
                fun ids(top: org.apache.lucene.search.TopDocs) =
                    top.scoreDocs.map { searcher.storedFields().document(it.doc).get("chunk_id") }

                val query = vector(topic, noise = 0.3f)
                searcher.search(KnnFloatVectorQuery("vector", query, 30), 30) // прогрев
                started = System.nanoTime()
                val byVector = ids(searcher.search(KnnFloatVectorQuery("vector", query, 30), 30))
                val knnMs = (System.nanoTime() - started) / 1e6

                // Русская морфология: «возврат платежа» находит «платежей» и «возврата»
                started = System.nanoTime()
                val byText = ids(searcher.search(QueryParser("text", RussianAnalyzer()).parse("возврат платежа"), 30))
                val bm25Ms = (System.nanoTime() - started) / 1e6

                // Объединение рангов (RRF, k = 60), как в плане
                val fused = (byVector.withIndex() + byText.withIndex())
                    .groupBy({ it.value }, { 1.0 / (60 + it.index + 1) })
                    .mapValues { it.value.sum() }
                    .entries.sortedByDescending { it.value }.map { it.key }

                println("[lucene] $docCount документов × $dims измерений: индексация $indexMs мс, размер %.0f МБ".format(sizeMb))
                println("[lucene] векторный поиск %.1f мс, BM25 %.1f мс".format(knnMs, bm25Ms))
                println("[lucene] по вектору: ${byVector.take(3)}, по тексту: ${byText.take(3)}, после RRF: ${fused.take(3)}")

                assertTrue(byVector.take(2).containsAll(listOf("both", "vector-only")), "по вектору: $byVector")
                assertTrue(byText.take(2).containsAll(listOf("both", "text-only")), "по тексту: $byText")
                assertEquals("both", fused.first(), "документ, найденный обоими способами, должен быть первым")
                assertTrue(fused.take(3).containsAll(listOf("vector-only", "text-only")))
            }
        }
    }
}
