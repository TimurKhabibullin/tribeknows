package dev.tribeknows.spikes

import dev.langchain4j.data.segment.TextSegment
import dev.langchain4j.model.embedding.EmbeddingModel
import dev.langchain4j.model.embedding.onnx.HuggingFaceTokenCountEstimator
import dev.langchain4j.model.embedding.onnx.allminilml6v2q.AllMiniLmL6V2QuantizedEmbeddingModel
import dev.langchain4j.model.embedding.onnx.bgesmallenv15q.BgeSmallEnV15QuantizedEmbeddingModel
import dev.langchain4j.model.embedding.onnx.e5smallv2.E5SmallV2EmbeddingModel
import dev.langchain4j.model.embedding.onnx.e5smallv2q.E5SmallV2QuantizedEmbeddingModel
import org.apache.lucene.analysis.en.EnglishAnalyzer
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
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.test.Test

/**
 * Замер «RAG на ноутбуке»: эмбеддинги в JVM на процессоре, индекс и гибридный поиск в Lucene.
 * Данные — исходники JDK (модуль java.base), нарезанные на чанки до 350 токенов.
 * Запуск: ./gradlew :spikes:test --tests '*RagOnLaptopBenchmark' -Ptribe.bench=true
 */
class RagOnLaptopBenchmark {
    private data class Chunk(val path: String, val text: String, val tokens: Int)

    private val report = StringBuilder()
    private fun say(line: String) {
        println("[bench] $line")
        report.appendLine(line)
    }

    private fun ms(startNanos: Long) = (System.nanoTime() - startNanos) / 1e6

    private fun loadChunks(limit: Int, maxTokens: Int = 350): List<Chunk> {
        val srcZip = Path.of(System.getProperty("java.home"), "lib", "src.zip")
        val counter = HuggingFaceTokenCountEstimator()
        val chunks = ArrayList<Chunk>(limit)
        ZipFile(srcZip.toFile()).use { zip ->
            val entries = zip.entries().asSequence()
                .filter { it.name.startsWith("java.base/java/") && it.name.endsWith(".java") }
                .sortedBy { it.name }
                // Берём файлы равномерно по всему модулю, а не только начало алфавита
                .toList().let { all -> all.shuffled(java.util.Random(7)) }
            for (entry in entries) {
                if (chunks.size >= limit) break
                val lines = zip.getInputStream(entry).bufferedReader().readLines()
                val current = StringBuilder()
                var tokens = 0
                fun flush() {
                    if (tokens >= 40 && chunks.size < limit) chunks += Chunk(entry.name, current.toString(), tokens)
                    current.setLength(0)
                    tokens = 0
                }
                for (line in lines) {
                    if (line.isBlank()) continue
                    val t = counter.estimateTokenCountInText(line).coerceAtMost(maxTokens)
                    if (tokens + t > maxTokens) flush()
                    current.append(line.take(1200)).append('\n')
                    tokens += t
                }
                flush()
            }
        }
        return chunks
    }

    private fun throughput(model: EmbeddingModel, segments: List<TextSegment>): Double {
        val started = System.nanoTime()
        segments.chunked(64).forEach { model.embedAll(it) }
        return segments.size / (ms(started) / 1000)
    }

    private fun percentile(values: List<Double>, p: Double): Double {
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * p).toInt()]
    }

    private fun rssMb(): Long = runCatching {
        val p = ProcessBuilder("ps", "-o", "rss=", "-p", ProcessHandle.current().pid().toString()).start()
        p.inputStream.bufferedReader().readText().trim().toLong() / 1024
    }.getOrDefault(-1)

    @Test
    fun `rag pipeline on a laptop`() {
        assumeTrue(System.getProperty("tribe.bench") == "true", "замер запускается только с -Ptribe.bench=true")
        val total = System.getProperty("tribe.bench.chunks").toInt()

        say("os=${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}, " +
            "java=${Runtime.version()}, cores=${Runtime.getRuntime().availableProcessors()}")

        var started = System.nanoTime()
        val chunks = loadChunks(total)
        say("chunks=${chunks.size} from ${chunks.map { it.path }.distinct().size} files, " +
            "avgTokens=${chunks.sumOf { it.tokens } / chunks.size}, maxTokens=${chunks.maxOf { it.tokens }}, " +
            "chars=${chunks.sumOf { it.text.length }}, chunkingMs=${ms(started).toLong()}")

        // 1. Сравнение моделей на первой тысяче чанков
        val sample = chunks.take(1000)
        val models: List<Triple<String, String, () -> EmbeddingModel>> = listOf(
            Triple("all-MiniLM-L6-v2 (quantized)", "", { AllMiniLmL6V2QuantizedEmbeddingModel() }),
            Triple("bge-small-en-v1.5 (quantized)", "", { BgeSmallEnV15QuantizedEmbeddingModel() }),
            Triple("e5-small-v2 (quantized)", "passage: ", { E5SmallV2QuantizedEmbeddingModel() }),
            Triple("e5-small-v2 (float32)", "passage: ", { E5SmallV2EmbeddingModel() }),
        )
        for ((name, prefix, factory) in models) {
            started = System.nanoTime()
            val model = factory()
            val dim = model.embed("warm up").content().dimension()
            val loadMs = ms(started)
            val segments = sample.map { TextSegment.from(prefix + it.text) }
            throughput(model, segments.take(64)) // прогрев
            val started1 = System.nanoTime()
            segments.take(100).forEach { model.embed(it) }
            val singleMs = ms(started1) / 100
            val perSecond = throughput(model, segments)
            say("model=$name dim=$dim loadMs=${loadMs.toLong()} singleMs=%.1f chunksPerSec=%.1f".format(singleMs, perSecond))
        }

        // 2. Полный конвейер на основной модели
        val model = E5SmallV2QuantizedEmbeddingModel()
        started = System.nanoTime()
        val vectors = ArrayList<FloatArray>(chunks.size)
        chunks.chunked(64).forEach { batch ->
            model.embedAll(batch.map { TextSegment.from("passage: " + it.text) }).content().forEach { vectors += it.vector() }
        }
        val embedMs = ms(started)
        say("embedAll: chunks=${chunks.size} seconds=%.1f chunksPerSec=%.1f".format(embedMs / 1000, chunks.size / (embedMs / 1000)))

        val indexPath = Files.createTempDirectory("tribe-bench-index")
        started = System.nanoTime()
        FSDirectory.open(indexPath).use { dir ->
            IndexWriter(dir, IndexWriterConfig(EnglishAnalyzer())).use { writer ->
                chunks.forEachIndexed { i, c ->
                    writer.addDocument(Document().apply {
                        add(StringField("path", c.path, Field.Store.YES))
                        add(TextField("text", c.text, Field.Store.NO))
                        add(KnnFloatVectorField("vector", vectors[i], VectorSimilarityFunction.COSINE))
                    })
                }
            }
        }
        val indexMs = ms(started)
        val sizeMb = Files.walk(indexPath).filter { Files.isRegularFile(it) }.mapToLong { Files.size(it) }.sum() / 1e6
        say("index: ms=${indexMs.toLong()} sizeMb=%.1f".format(sizeMb))

        // 3. Гибридный поиск
        val queries = listOf(
            "how to sort a list using a comparator",
            "read all lines from a file into a list",
            "thread pool that runs tasks periodically",
            "parse an integer from a string and handle invalid format",
            "hash map resize when load factor is exceeded",
            "atomic compare and set operation",
            "format a date and time with a pattern",
            "copy a file replacing the existing one",
            "split a string by a regular expression",
            "optional value or a default when empty",
            "group stream elements by a key",
            "lock that allows many readers and one writer",
            "rounding mode for decimal arithmetic",
            "decode bytes as utf-8 text",
            "reference that does not prevent garbage collection",
            "iterate over the entries of a map",
            "random number within a range",
            "append characters to a mutable string",
            "encode a url query parameter",
            "wait for several futures to complete",
        )
        FSDirectory.open(indexPath).use { dir ->
            DirectoryReader.open(dir).use { reader ->
                val searcher = IndexSearcher(reader)
                val parser = QueryParser("text", EnglishAnalyzer())
                val embedTimes = ArrayList<Double>()
                val knnTimes = ArrayList<Double>()
                val bm25Times = ArrayList<Double>()
                val totalTimes = ArrayList<Double>()
                val examples = LinkedHashMap<String, String>()
                repeat(6) { round ->
                    for (q in queries) {
                        val t0 = System.nanoTime()
                        val qv = model.embed("query: $q").content().vector()
                        val t1 = System.nanoTime()
                        val byVector = searcher.search(KnnFloatVectorQuery("vector", qv, 30), 30).scoreDocs.map { it.doc }
                        val t2 = System.nanoTime()
                        val byText = searcher.search(parser.parse(QueryParser.escape(q)), 30).scoreDocs.map { it.doc }
                        val t3 = System.nanoTime()
                        val fused = (byVector.withIndex() + byText.withIndex())
                            .groupBy({ it.value }, { 1.0 / (60 + it.index + 1) })
                            .mapValues { it.value.sum() }.entries.sortedByDescending { it.value }.map { it.key }
                        val t4 = System.nanoTime()
                        if (round > 0) { // первый круг — прогрев
                            embedTimes += (t1 - t0) / 1e6
                            knnTimes += (t2 - t1) / 1e6
                            bm25Times += (t3 - t2) / 1e6
                            totalTimes += (t4 - t0) / 1e6
                        }
                        examples[q] = fused.take(3).joinToString(", ") {
                            searcher.storedFields().document(it).get("path").substringAfterLast('/')
                        }
                    }
                }
                fun line(name: String, v: List<Double>) =
                    say("search.$name: p50=%.1f p95=%.1f max=%.1f ms (n=${v.size})".format(percentile(v, 0.5), percentile(v, 0.95), v.max()))
                line("embedQuery", embedTimes)
                line("vector", knnTimes)
                line("bm25", bm25Times)
                line("total", totalTimes)
                examples.forEach { (q, top) -> say("top3[$q] = $top") }
            }
        }

        val heapMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024)
        say("memory: heapUsedMb=$heapMb rssMb=${rssMb()}")

        File(System.getProperty("tribe.bench.out")).apply { parentFile.mkdirs() }.writeText(report.toString())
    }
}
