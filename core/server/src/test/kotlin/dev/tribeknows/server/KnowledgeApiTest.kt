package dev.tribeknows.server

import dev.tribeknows.engine.SecretStore
import dev.tribeknows.engine.TribePaths
import dev.tribeknows.llm.LlmEvent
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.llm.LlmRequest
import dev.tribeknows.llm.embed.EmbeddingProvider
import dev.tribeknows.protocol.AddSourcesRequest
import dev.tribeknows.protocol.AnalysisEstimate
import dev.tribeknows.protocol.AnalysisPaths
import dev.tribeknows.protocol.CodeIndexInfo
import dev.tribeknows.protocol.CodePaths
import dev.tribeknows.protocol.ServiceFacts
import kotlin.io.path.copyToRecursively
import dev.tribeknows.protocol.AddSourcesResponse
import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.CoreDescriptor
import dev.tribeknows.protocol.CoreEvent
import dev.tribeknows.protocol.KnowledgePaths
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.Project
import dev.tribeknows.protocol.ProviderTestResponse
import dev.tribeknows.protocol.QueueState
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.SearchResponse
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.Source
import dev.tribeknows.protocol.SourceStatus
import dev.tribeknows.protocol.TokenUsage
import dev.tribeknows.protocol.TribeJson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.sqrt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class WordEmbeddings : EmbeddingProvider {
    override val modelId = "local:multilingual-e5-small"
    override val dimension = 128
    override val maxTokens = 200
    override fun countTokens(text: String) = text.split(Regex("\\s+")).size
    override fun embedDocuments(texts: List<String>) = texts.map(::embedQuery)
    override fun embedQuery(text: String): FloatArray {
        val v = FloatArray(dimension)
        text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 2 }.forEach { v[Math.floorMod(it.take(6).hashCode(), dimension)] += 1f }
        val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat().takeIf { it > 0 } ?: 1f
        return FloatArray(dimension) { v[it] / n }
    }
}

private class EchoGateway : LlmGateway {
    override fun chatStream(request: LlmRequest): Flow<LlmEvent> = flow {
        emit(LlmEvent.Delta("Дежурный эскалирует SEV-1 техническому директору [1]."))
        emit(LlmEvent.Done(TokenUsage(10, 5), request.model.model))
    }
    override suspend fun test(model: ModelSettings, apiKey: String?) = ProviderTestResponse(true, "ok")
}

class KnowledgeApiTest {
    private val home = Files.createTempDirectory("tribe-api")
    private val paths = TribePaths(home)
    private val server = CoreServer(paths, "1.0.0", gateway = EchoGateway(), secrets = SecretStore { null }, embeddingFactory = { _, _ -> WordEmbeddings() })
    private val d: CoreDescriptor = server.start()
    private val http = HttpClient.newHttpClient()
    private val formats = Path.of(System.getProperty("tribe.testdata"), "formats")

    @AfterTest
    fun stop() = server.stop()

    private fun req(path: String) = HttpRequest.newBuilder(URI("http://127.0.0.1:${d.port}$path"))
        .header("Authorization", "Bearer ${d.token}").header("Content-Type", "application/json")

    private fun get(path: String) = http.send(req(path).GET().build(), HttpResponse.BodyHandlers.ofString())
    private fun post(path: String, body: String) = http.send(req(path).POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())

    private fun awaitReady() {
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            val state = TribeJson.decodeFromString(QueueState.serializer(), get(KnowledgePaths.JOBS).body())
            if (state.jobs.isNotEmpty() && state.jobs.none { it.state.name in setOf("QUEUED", "RUNNING") }) return
            Thread.sleep(50)
        }
        error("загрузка не завершилась")
    }

    @Test
    fun `knowledge base end to end over http with events`() {
        // Подписка на события до загрузки
        val events = CopyOnWriteArrayList<CoreEvent>()
        val stream = http.sendAsync(req(KnowledgePaths.EVENTS).GET().build(), HttpResponse.BodyHandlers.ofLines())
        Thread {
            runCatching {
                stream.get().body().forEach { line ->
                    if (line.startsWith("data: ")) events += TribeJson.decodeFromString(CoreEvent.serializer(), line.removePrefix("data: "))
                }
            }
        }.apply { isDaemon = true }.start()
        Thread.sleep(300)

        val project = TribeJson.decodeFromString(Project.serializer(), post(KnowledgePaths.PROJECTS, """{"name":"Shop"}""").body())
        assertEquals(400, post(KnowledgePaths.PROJECTS, """{"name":"shop"}""").statusCode(), "имя проекта уникально")

        val add = AddSourcesRequest(Scope.project(project.id), listOf(formats.resolve("oncall.pdf").toString(), formats.resolve("guide.md").toString()))
        val added = TribeJson.decodeFromString(AddSourcesResponse.serializer(), post(KnowledgePaths.SOURCES, TribeJson.encodeToString(AddSourcesRequest.serializer(), add)).body())
        assertEquals(2, added.queued.size)
        awaitReady()

        val sources = TribeJson.decodeFromString(ListSerializer(Source.serializer()), get("${KnowledgePaths.SOURCES}?projectId=${project.id}").body())
        assertTrue(sources.all { it.status == SourceStatus.READY })

        val found = TribeJson.decodeFromString(SearchResponse.serializer(),
            post(KnowledgePaths.SEARCH, """{"query":"эскалация SEV-1","projectId":"${project.id}"}""").body())
        assertEquals("oncall.pdf", found.hits.first().link.title)
        assertEquals(2, found.hits.first().link.page)

        Thread.sleep(300)
        assertTrue(events.any { it is CoreEvent.JobChanged && it.job.state.name == "DONE" }, events.toString())
        assertTrue(events.any { it is CoreEvent.SourceChanged && it.source.status == SourceStatus.READY })
        assertTrue(events.any { it is CoreEvent.RegistryChanged })

        // Ответ со ссылками через /chat
        http.send(req("/api/v1/settings").PUT(HttpRequest.BodyPublishers.ofString("""{"chat":{"provider":"OLLAMA","model":"m"}}""")).build(), HttpResponse.BodyHandlers.ofString())
        val chat = post("/api/v1/chat", """{"messages":[{"role":"USER","text":"Кому эскалируется SEV-1?"}],"projectId":"${project.id}"}""").body()
        val chatEvents = chat.lines().filter { it.startsWith("data: ") }.map { TribeJson.decodeFromString(ChatEvent.serializer(), it.removePrefix("data: ")) }
        val citations = chatEvents.filterIsInstance<ChatEvent.Citations>().single()
        assertEquals("oncall.pdf", citations.citations.single().link.title)

        // Удаление проекта удаляет и данные на диске
        assertEquals(204, http.send(req("${KnowledgePaths.PROJECTS}/${project.id}").DELETE().build(), HttpResponse.BodyHandlers.ofString()).statusCode())
        assertTrue(!Files.exists(paths.scopeDir(Scope.project(project.id))))
    }

    @Test
    fun `service discovery and resolution`() {
        val repo = Files.createTempDirectory("tribe-repo")
        Files.createDirectories(repo.resolve(".tribe"))
        Files.writeString(repo.resolve(".tribe/service.yaml"), "name: payments\nproject: Shop\n")
        val discovered = post(KnowledgePaths.SERVICES_DISCOVER, """{"path":"${repo.toString().replace("\\", "\\\\")}"}""").body()
        assertTrue("\"registered\"" in discovered && "payments" in discovered, discovered)
        val resolved = get("${KnowledgePaths.SERVICES_RESOLVE}?path=${repo.resolve("src").toUri().path}")
        assertEquals(200, resolved.statusCode())
        assertEquals("payments", TribeJson.decodeFromString(Service.serializer(), resolved.body()).name)
        assertEquals(204, get("${KnowledgePaths.SERVICES_RESOLVE}?path=/").statusCode())
    }

    private fun mcp(body: String): String {
        val r = http.send(req(KnowledgePaths.MCP).header("Accept", "application/json, text/event-stream").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, r.statusCode(), r.body())
        val type = r.headers().firstValue("Content-Type").orElse("")
        return if (type.startsWith("text/event-stream")) r.body().lines().first { it.startsWith("data:") }.removePrefix("data:").trim() else r.body()
    }

    @Test
    fun `mcp over http lists tools and searches`() {
        val project = TribeJson.decodeFromString(Project.serializer(), post(KnowledgePaths.PROJECTS, """{"name":"Shop"}""").body())
        post(KnowledgePaths.SOURCES, TribeJson.encodeToString(AddSourcesRequest.serializer(), AddSourcesRequest(Scope.project(project.id), listOf(formats.resolve("oncall.pdf").toString()))))
        awaitReady()

        val init = mcp("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}""")
        assertTrue("tribeknows" in init, init)
        val tools = TribeJson.parseToJsonElement(mcp("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""")).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
        assertEquals(
            setOf("list_projects", "list_services", "search_knowledge", "ask", "add_document", "ingestion_status", "get_guidelines", "get_service_context", "reindex", "generate_tests", "generate_crud", "generate_code"),
            tools.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet(),
        )
        val search = mcp("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"search_knowledge","arguments":{"query":"SEV-1"}}}""")
        assertTrue("oncall.pdf, стр. 2" in search, search)

        val unknown = mcp("""{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"search_knowledge","arguments":{"query":"x","project":"Нет такого"}}}""")
        assertTrue("\"isError\":true" in unknown && "не найден" in unknown, unknown)

        assertEquals(401, http.send(HttpRequest.newBuilder(URI("http://127.0.0.1:${d.port}${KnowledgePaths.MCP}")).POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString()).statusCode())
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun `code index, analysis estimate and service context`() {
        val root = Files.createTempDirectory("tribe-api-code").toRealPath().resolve("shop-orders")
        Path.of(System.getProperty("tribe.testdata"), "code", "shop-orders").copyToRecursively(root, followLinks = false, overwrite = false)
        val project = TribeJson.decodeFromString(Project.serializer(), post(KnowledgePaths.PROJECTS, """{"name":"Shop"}""").body())
        val service = TribeJson.decodeFromString(
            Service.serializer(),
            post(KnowledgePaths.SERVICES, """{"projectId":"${project.id}","name":"orders","rootPath":"$root","writeServiceYaml":false}""").body(),
        )
        awaitReady()
        val info = TribeJson.decodeFromString(CodeIndexInfo.serializer(), get(CodePaths.code(service.id)).body())
        assertTrue(info.files >= 20, info.toString())

        val changed = post(CodePaths.FILES_CHANGED, """{"paths":["$root/src/main/java/com/example/orders/OrdersApplication.java"]}""")
        assertEquals(200, changed.statusCode(), changed.body())

        val estimate = TribeJson.decodeFromString(AnalysisEstimate.serializer(), post(AnalysisPaths.estimate(service.id), "{}").body())
        assertTrue(estimate.blockedReason!!.contains("Модель анализа не выбрана"), estimate.toString())
        assertEquals(409, post(AnalysisPaths.analyze(service.id), "{}").statusCode(), "без модели анализ не запускается")

        val facts = TribeJson.decodeFromString(ServiceFacts.serializer(), get(AnalysisPaths.facts(service.id)).body())
        assertEquals("3.5.4", facts.springBootVersion)

        val context = mcp("""{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"get_service_context","arguments":{"service":"orders"}}}""")
        assertTrue("POST /api/v1/orders/{id}/pay" in context && "Заметок нет" in context, context)
        val guidelines = mcp("""{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"get_guidelines","arguments":{"cwd":"$root/src"}}}""")
        assertTrue("пока нет заметок" in guidelines, guidelines)
        val search = mcp("""{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"search_knowledge","arguments":{"query":"OrderNotFoundException","cwd":"$root"}}}""")
        assertTrue("OrderNotFoundException.java" in search, search)

        val settings = http.send(req(AnalysisPaths.projectSettings(project.id)).PUT(HttpRequest.BodyPublishers.ofString("""{"localOnly":true}""")).build(), HttpResponse.BodyHandlers.ofString())
        assertTrue(TribeJson.decodeFromString(Project.serializer(), settings.body()).localOnly)
    }

    @Test
    fun `stdio proxy forwards messages and injects the working directory`() {
        val repo = Files.createTempDirectory("tribe-repo")
        val project = TribeJson.decodeFromString(Project.serializer(), post(KnowledgePaths.PROJECTS, """{"name":"Shop"}""").body())
        post(KnowledgePaths.PROJECTS, """{"name":"Other"}""")
        post(KnowledgePaths.SERVICES, """{"projectId":"${project.id}","name":"payments","rootPath":"${repo.toString().replace("\\", "\\\\")}"}""")

        val out = ByteArrayOutputStream()
        McpStdioProxy(paths, cwd = repo.resolve("src").toString(), out = PrintStream(out, true, "UTF-8"), log = {}).run(sequenceOf(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}""",
            """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
            """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"list_services","arguments":{}}}""",
            "not json",
        ))
        val lines = out.toString("UTF-8").lines().filter { it.isNotBlank() }
        assertEquals(3, lines.size, lines.joinToString("\n"))
        assertTrue("\"id\":1" in lines[0])
        // Проектов два, но рабочий каталог внутри сервиса payments — проект определён по нему
        assertTrue("payments" in lines[1] && "\"isError\":false" in lines[1], lines[1])
        assertTrue("-32700" in lines[2])
    }
}
