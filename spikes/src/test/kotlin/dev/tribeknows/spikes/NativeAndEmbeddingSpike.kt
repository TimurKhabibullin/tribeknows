package dev.tribeknows.spikes

import dev.langchain4j.data.segment.TextSegment
import dev.langchain4j.model.embedding.onnx.e5smallv2q.E5SmallV2QuantizedEmbeddingModel
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Риски: загрузка нативных библиотек и скорость локальных эмбеддингов.
 * Модель e5-small-v2 (квантованная) взята как образец: у многоязычной multilingual-e5-small
 * та же архитектура (12 слоёв, 384 измерения), поэтому скорость сопоставима.
 */
class NativeAndEmbeddingSpike {
    private val os = "${System.getProperty("os.name")} ${System.getProperty("os.arch")}, " +
        "Java ${Runtime.version().feature()}, ядер: ${Runtime.getRuntime().availableProcessors()}"

    @Test
    fun `sqlite native library loads`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            c.createStatement().use { st ->
                st.execute("create table t(id integer primary key, v text)")
                st.execute("insert into t(v) values ('ок')")
                val rs = st.executeQuery("select sqlite_version(), (select v from t)")
                rs.next()
                println("[sqlite] версия ${rs.getString(1)} на $os")
                assertEquals("ок", rs.getString(2))
            }
        }
    }

    @Test
    fun `local embedding speed`() {
        val model = E5SmallV2QuantizedEmbeddingModel()
        // Около 350 токенов — целевой размер чанка из плана
        val sentence = "The order service validates the request, reserves stock, charges the payment provider and " +
            "publishes an OrderCreated event to Kafka so that the shipping service can start delivery. "
        val chunk = "passage: " + sentence.repeat(10)
        val segments = (1..64).map { TextSegment.from("$chunk #$it") }

        val warm = model.embed(chunk).content()
        assertEquals(384, warm.dimension())

        var started = System.nanoTime()
        repeat(16) { model.embed(segments[it]) }
        val single = (System.nanoTime() - started) / 1e6 / 16

        started = System.nanoTime()
        val all = model.embedAll(segments).content()
        val batchTotal = (System.nanoTime() - started) / 1e6
        assertEquals(64, all.size)

        val perSecond = 64 / (batchTotal / 1000)
        println("[embeddings] $os")
        println("[embeddings] один чанк ~350 токенов: %.1f мс".format(single))
        println("[embeddings] пакет из 64 чанков: %.0f мс, %.1f чанков/с".format(batchTotal, perSecond))
        println("[embeddings] оценка для 10 000 чанков: %.1f мин".format(10_000 / perSecond / 60))

        // Близкие по смыслу тексты должны быть ближе далёких — модель действительно работает
        fun cos(a: FloatArray, b: FloatArray) = a.indices.sumOf { (a[it] * b[it]).toDouble() }
        val q = model.embed("query: how are payments charged?").content().vector()
        val near = model.embed("passage: the service charges the payment provider").content().vector()
        val far = model.embed("passage: the cat sleeps on the warm windowsill").content().vector()
        assertTrue(cos(q, near) > cos(q, far))
    }
}
