package dev.tribeknows.llm.embed

import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration

/** Встроенная модель: файлы, которые скачиваются при первом запуске, и как с ней работать. */
data class LocalModelSpec(
    val name: String,
    val files: List<ModelFile>,
    val dimension: Int,
    val maxSequence: Int,
    val queryPrefix: String,
    val documentPrefix: String,
) {
    val modelFile: ModelFile get() = files.first { it.name.endsWith(".onnx") }
    val tokenizerFile: ModelFile get() = files.first { it.name == "tokenizer.json" }
}

data class ModelFile(val name: String, val url: String, val sha256: String, val size: Long)

object LocalModels {
    private const val HF = "https://huggingface.co"

    /** Многоязычные модели семейства e5 в квантованном формате ONNX (FR-9.3). */
    val ALL: List<LocalModelSpec> = listOf(
        LocalModelSpec(
            name = "multilingual-e5-small",
            files = listOf(
                ModelFile(
                    "model_quantized.onnx",
                    "$HF/Xenova/multilingual-e5-small/resolve/main/onnx/model_quantized.onnx",
                    "f80102d3f2a1229f387d3c81909990d8945513e347b0eab049f7de3c6f98c193",
                    118_308_185,
                ),
                ModelFile(
                    "tokenizer.json",
                    "$HF/Xenova/multilingual-e5-small/resolve/main/tokenizer.json",
                    "0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39",
                    17_082_730,
                ),
            ),
            dimension = 384,
            maxSequence = 512,
            queryPrefix = "query: ",
            documentPrefix = "passage: ",
        ),
        LocalModelSpec(
            name = "multilingual-e5-base",
            files = listOf(
                ModelFile(
                    "model_quantized.onnx",
                    "$HF/Xenova/multilingual-e5-base/resolve/main/onnx/model_quantized.onnx",
                    "df7a9a29309e3ad491e1783adf8baee710262cc06079c7cbab63c630277fac94",
                    278_647_662,
                ),
                ModelFile(
                    "tokenizer.json",
                    "$HF/Xenova/multilingual-e5-base/resolve/main/tokenizer.json",
                    "62c24cdc13d4c9952d63718d6c9fa4c287974249e16b7ade6d5a85e7bbb75626",
                    17_082_660,
                ),
            ),
            dimension = 768,
            maxSequence = 512,
            queryPrefix = "query: ",
            documentPrefix = "passage: ",
        ),
    )

    fun find(name: String): LocalModelSpec? = ALL.firstOrNull { it.name == name }
}

/** Загрузка файлов модели с проверкой контрольной суммы. Повторный вызов ничего не качает. */
class ModelDownloader(
    private val modelsDir: Path,
    private val progress: (model: String, doneBytes: Long, totalBytes: Long, finished: Boolean) -> Unit = { _, _, _, _ -> },
) {
    private val log = LoggerFactory.getLogger(ModelDownloader::class.java)
    private val http = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(20))
        .build()

    fun dir(spec: LocalModelSpec): Path = modelsDir.resolve(spec.name)

    fun isInstalled(spec: LocalModelSpec): Boolean =
        spec.files.all { f -> dir(spec).resolve(f.name).let { Files.isRegularFile(it) && Files.size(it) == f.size } }

    @Synchronized
    fun ensure(spec: LocalModelSpec): Path {
        val target = dir(spec)
        if (isInstalled(spec)) return target
        Files.createDirectories(target)
        val total = spec.files.sumOf { it.size }
        var before = 0L
        for (file in spec.files) {
            val dest = target.resolve(file.name)
            if (!(Files.isRegularFile(dest) && Files.size(dest) == file.size)) {
                log.info("Загрузка {} ({} МБ)", file.url, file.size / 1_000_000)
                download(file, dest) { done -> progress(spec.name, before + done, total, false) }
            }
            before += file.size
        }
        progress(spec.name, total, total, true)
        return target
    }

    private fun download(file: ModelFile, dest: Path, onProgress: (Long) -> Unit) {
        val part = dest.resolveSibling(dest.fileName.toString() + ".part")
        val request = HttpRequest.newBuilder(URI(file.url)).timeout(Duration.ofMinutes(30)).GET().build()
        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: IOException) {
            throw EmbeddingException("Не удалось скачать модель: ${e.message}. Проверьте доступ к huggingface.co", e)
        }
        if (response.statusCode() != 200) {
            response.body().close()
            throw EmbeddingException("Не удалось скачать ${file.url}: HTTP ${response.statusCode()}")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        var lastReport = 0L
        response.body().use { input ->
            Files.newOutputStream(part).use { out ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    done += n
                    if (done - lastReport > 4_000_000) {
                        lastReport = done
                        onProgress(done)
                    }
                }
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != file.sha256) {
            Files.deleteIfExists(part)
            throw EmbeddingException("Контрольная сумма ${file.name} не совпала: файл повреждён или подменён")
        }
        Files.move(part, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        onProgress(done)
    }
}
