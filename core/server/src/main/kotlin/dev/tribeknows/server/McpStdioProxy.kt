package dev.tribeknows.server

import dev.tribeknows.engine.TribePaths
import dev.tribeknows.protocol.ApiPaths
import dev.tribeknows.protocol.CoreDescriptor
import dev.tribeknows.protocol.KnowledgePaths
import dev.tribeknows.protocol.TribeJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * `tribe mcp` — посредник между stdio внешнего агента и HTTP-интерфейсом ядра.
 * Индекс Lucene допускает один пишущий процесс, поэтому посредник не открывает данные сам,
 * а подключается к работающему ядру или запускает его.
 *
 * Каждая строка stdin — сообщение JSON-RPC; ответы ядра пишутся в stdout по строке.
 * В вызовы инструментов подставляется рабочий каталог клиента: по нему ядро определяет сервис (FR-8.2).
 */
class McpStdioProxy(
    private val paths: TribePaths,
    private val cwd: String = System.getProperty("user.dir"),
    private val out: PrintStream = System.out,
    private val log: (String) -> Unit = { System.err.println("[tribe mcp] $it") },
) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).version(HttpClient.Version.HTTP_1_1).build()
    private var descriptor: CoreDescriptor? = null

    fun run(input: Sequence<String>) {
        for (line in input) {
            if (line.isBlank()) continue
            val message = runCatching { TribeJson.parseToJsonElement(line).jsonObject }.getOrElse {
                out.println("""{"jsonrpc":"2.0","id":null,"error":{"code":-32700,"message":"Parse error"}}""")
                out.flush()
                continue
            }
            val id = message["id"]
            val forwarded = withCwd(message)
            val responses = try {
                send(forwarded.toString())
            } catch (e: Exception) {
                log("Ядро недоступно: ${e.message}")
                if (id == null) emptyList()
                else listOf(buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("error", buildJsonObject { put("code", -32603); put("message", "Ядро TribeKnows недоступно: ${e.message}") })
                }.toString())
            }
            responses.forEach { out.println(it) }
            out.flush()
        }
    }

    private fun withCwd(message: JsonObject): JsonObject {
        if (message["method"]?.jsonPrimitive?.contentOrNull != "tools/call") return message
        val params = message["params"]?.jsonObject ?: return message
        val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
        if ("cwd" in args) return message
        val newParams = JsonObject(params + ("arguments" to JsonObject(args + ("cwd" to JsonPrimitive(cwd)))))
        return JsonObject(message + ("params" to newParams))
    }

    /** Ответ ядра — JSON или поток SSE; из потока берутся все сообщения `data:`. */
    private fun send(body: String): List<String> {
        val d = ensureCore()
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:${d.port}${KnowledgePaths.MCP}"))
            .header("Authorization", "Bearer ${d.token}")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .timeout(Duration.ofMinutes(10))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (e: java.io.IOException) {
            descriptor = null // ядро перезапустилось — переподключимся на следующем сообщении
            throw e
        }
        if (response.statusCode() == 202 || response.body().isBlank()) return emptyList()
        if (response.statusCode() == 401) {
            descriptor = null
            throw IllegalStateException("ядро отклонило токен (HTTP 401)")
        }
        val type = response.headers().firstValue("Content-Type").orElse("")
        return if (type.startsWith("text/event-stream")) {
            response.body().split("\n\n").mapNotNull { event ->
                event.lines().filter { it.startsWith("data:") }.joinToString("\n") { it.removePrefix("data:").trim() }.takeIf { it.isNotEmpty() }
            }
        } else listOf(response.body().trim())
    }

    private fun ensureCore(): CoreDescriptor {
        descriptor?.let { return it }
        readAlive()?.let { descriptor = it; return it }
        log("Ядро не запущено — запускаю")
        startCore()
        val deadline = System.currentTimeMillis() + 40_000
        while (System.currentTimeMillis() < deadline) {
            readAlive()?.let { descriptor = it; return it }
            Thread.sleep(150)
        }
        throw IllegalStateException("ядро не запустилось за 40 секунд, журнал: ${paths.logDir.resolve("core-stdout.log")}")
    }

    private fun readAlive(): CoreDescriptor? {
        val file = paths.descriptorFile
        if (!Files.isRegularFile(file)) return null
        val d = runCatching { TribeJson.decodeFromString(CoreDescriptor.serializer(), Files.readString(file)) }.getOrNull() ?: return null
        val ok = runCatching {
            val r = http.send(
                HttpRequest.newBuilder(URI("http://127.0.0.1:${d.port}${ApiPaths.HEALTH}")).header("Authorization", "Bearer ${d.token}")
                    .timeout(Duration.ofSeconds(3)).GET().build(),
                HttpResponse.BodyHandlers.discarding(),
            )
            r.statusCode() == 200
        }.getOrDefault(false)
        return if (ok) d else null
    }

    /** Ядро запускается тем же Java и с тем же classpath, что и посредник, и живёт отдельно от него. */
    private fun startCore() {
        val javaExe = ProcessHandle.current().info().command().orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString())
        Files.createDirectories(paths.logDir)
        ProcessBuilder(javaExe, "-Xmx2g", "-Dfile.encoding=UTF-8", "-Dtribe.home=${paths.home}", "-cp", System.getProperty("java.class.path"), "dev.tribeknows.server.MainKt", "serve")
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(paths.logDir.resolve("core-stdout.log").toFile()))
            .redirectInput(ProcessBuilder.Redirect.from(java.io.File(if (System.getProperty("os.name").lowercase().contains("win")) "NUL" else "/dev/null")))
            .start()
    }
}
