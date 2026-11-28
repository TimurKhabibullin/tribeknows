package dev.tribeknows.server

import dev.tribeknows.engine.SecretStore
import dev.tribeknows.engine.TribePaths
import dev.tribeknows.llm.LlmEvent
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.llm.LlmRequest
import dev.tribeknows.protocol.ApiPaths
import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.CoreDescriptor
import dev.tribeknows.protocol.HealthResponse
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.ProviderTestResponse
import dev.tribeknows.protocol.Settings
import dev.tribeknows.protocol.TokenUsage
import dev.tribeknows.protocol.TribeJson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class CoreServerTest {
    private val paths = TribePaths(Files.createTempDirectory("tribe-core-test"))
    private val http = HttpClient.newHttpClient()
    private val servers = mutableListOf<CoreServer>()
    private val gateway = RecordingGateway()

    private class RecordingGateway : LlmGateway {
        @Volatile var lastKey: String? = null
        override fun chatStream(request: LlmRequest): Flow<LlmEvent> = flow {
            lastKey = request.apiKey
            emit(LlmEvent.Delta("Привет, "))
            emit(LlmEvent.Delta("мир"))
            emit(LlmEvent.Done(TokenUsage(5, 2), request.model.model))
        }
        override suspend fun test(model: ModelSettings, apiKey: String?) =
            ProviderTestResponse(apiKey == "secret", "проверено", 1)
    }

    private fun start(idle: Duration = 15.minutes): Pair<CoreServer, CoreDescriptor> {
        val server = CoreServer(paths, "1.2.3", idle, gateway, SecretStore { null })
        servers += server
        return server to server.start()
    }

    @AfterTest
    fun tearDown() = servers.forEach { it.stop() }

    private fun request(d: CoreDescriptor, path: String, token: String? = d.token): HttpRequest.Builder =
        HttpRequest.newBuilder(URI("http://127.0.0.1:${d.port}$path")).apply {
            if (token != null) header("Authorization", "Bearer $token")
            header("Content-Type", "application/json")
        }

    private fun send(b: HttpRequest.Builder): HttpResponse<String> = http.send(b.build(), HttpResponse.BodyHandlers.ofString())
    private fun body(json: String) = HttpRequest.BodyPublishers.ofString(json)

    @Test
    fun `health requires the token from the descriptor`() {
        val (_, d) = start()
        assertEquals(401, send(request(d, ApiPaths.HEALTH, token = null)).statusCode())
        assertEquals(401, send(request(d, ApiPaths.HEALTH, token = "wrong")).statusCode())

        val ok = send(request(d, ApiPaths.HEALTH))
        assertEquals(200, ok.statusCode())
        assertEquals("1.2.3", TribeJson.decodeFromString(HealthResponse.serializer(), ok.body()).version)
    }

    @Test
    fun `descriptor is private and removed on stop`() {
        val (server, d) = start()
        val onDisk = TribeJson.decodeFromString(CoreDescriptor.serializer(), Files.readString(paths.descriptorFile))
        assertEquals(d, onDisk)
        assertEquals(ProcessHandle.current().pid(), d.pid)
        if (paths.descriptorFile.fileSystem.supportedFileAttributeViews().contains("posix")) {
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(paths.descriptorFile),
            )
        }
        server.stop()
        assertFalse(Files.exists(paths.descriptorFile))
    }

    @Test
    fun `second instance on the same home is rejected and first keeps working`() {
        val (_, d) = start()
        assertFailsWith<AlreadyRunningException> { start() }
        assertEquals(200, send(request(d, ApiPaths.HEALTH)).statusCode())
        assertTrue(Files.exists(paths.descriptorFile), "неудачный запуск не должен стирать чужой описатель")
    }

    @Test
    fun `settings round trip and bad json is rejected`() {
        val (_, d) = start()
        val settings = Settings(chat = ModelSettings(ProviderKind.OLLAMA, "qwen3"))
        val json = TribeJson.encodeToString(Settings.serializer(), settings)

        assertEquals(200, send(request(d, ApiPaths.SETTINGS).PUT(body(json))).statusCode())
        val loaded = TribeJson.decodeFromString(Settings.serializer(), send(request(d, ApiPaths.SETTINGS)).body())
        assertEquals(settings, loaded)

        assertEquals(400, send(request(d, ApiPaths.SETTINGS).PUT(body("{not json"))).statusCode())
    }

    @Test
    fun `chat streams events and uses the key passed by the client`() {
        val (_, d) = start()
        send(request(d, ApiPaths.SETTINGS).PUT(body("""{"chat":{"provider":"OPENAI","model":"m"}}""")))
        assertEquals(204, send(request(d, ApiPaths.SECRETS).POST(body("""{"apiKeys":{"OPENAI":"secret"}}"""))).statusCode())

        val response = send(request(d, ApiPaths.CHAT).POST(body("""{"messages":[{"role":"USER","text":"привет"}]}""")))
        assertEquals(200, response.statusCode())
        assertTrue(response.headers().firstValue("Content-Type").get().startsWith("text/event-stream"))

        val events = response.body().lines().filter { it.startsWith("data: ") }
            .map { TribeJson.decodeFromString(ChatEvent.serializer(), it.removePrefix("data: ")) }
        assertEquals("Привет, мир", events.filterIsInstance<ChatEvent.Delta>().joinToString("") { it.text })
        assertIs<ChatEvent.Done>(events.last())
        assertEquals("secret", gateway.lastKey)

        val test = send(request(d, ApiPaths.PROVIDERS_TEST).POST(body("""{"model":{"provider":"OPENAI","model":"m"}}""")))
        assertTrue(TribeJson.decodeFromString(ProviderTestResponse.serializer(), test.body()).ok)

        // Ключ из запроса проверяется вместо сохранённого и не запоминается
        val wrong = send(request(d, ApiPaths.PROVIDERS_TEST).POST(body("""{"model":{"provider":"OPENAI","model":"m"},"apiKey":"other"}""")))
        assertFalse(TribeJson.decodeFromString(ProviderTestResponse.serializer(), wrong.body()).ok)
        val again = send(request(d, ApiPaths.PROVIDERS_TEST).POST(body("""{"model":{"provider":"OPENAI","model":"m"}}""")))
        assertTrue(TribeJson.decodeFromString(ProviderTestResponse.serializer(), again.body()).ok)
    }

    @Test
    fun `core stops itself after idle timeout`() {
        val (server, _) = start(idle = 300.milliseconds)
        val deadline = System.currentTimeMillis() + 5000
        while (!server.isStopped && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertTrue(server.isStopped)
        assertFalse(Files.exists(paths.descriptorFile))
    }

    @Test
    fun `presence keeps the core alive and shutdown stops it`() {
        val (server, d) = start(idle = 600.milliseconds)
        repeat(8) {
            Thread.sleep(150)
            assertEquals(204, send(request(d, ApiPaths.PRESENCE).POST(HttpRequest.BodyPublishers.noBody())).statusCode())
        }
        assertFalse(server.isStopped, "сигналы присутствия должны удерживать ядро")

        assertEquals(202, send(request(d, ApiPaths.SHUTDOWN).POST(HttpRequest.BodyPublishers.noBody())).statusCode())
        val deadline = System.currentTimeMillis() + 5000
        while (!server.isStopped && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertTrue(server.isStopped)
    }

    @Test
    fun `busy tracker never reports idle`() {
        var now = 0L
        val tracker = ActivityTracker(clock = { now })
        now = 10_000_000_000
        assertEquals(10, tracker.idleFor().inWholeSeconds)
        kotlinx.coroutines.runBlocking {
            tracker.track {
                now = 99_000_000_000
                assertEquals(Duration.ZERO, tracker.idleFor())
            }
        }
        assertEquals(Duration.ZERO, tracker.idleFor())
    }
}
