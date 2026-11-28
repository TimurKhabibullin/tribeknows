package dev.tribeknows.engine.analysis

import dev.tribeknows.engine.AnalysisFixture
import dev.tribeknows.engine.code.CodeFilesTest
import dev.tribeknows.llm.LlmEvent
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.llm.LlmRequest
import dev.tribeknows.protocol.JobState
import dev.tribeknows.protocol.JobType
import dev.tribeknows.protocol.ModelRole
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.NoteStatus
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.ProviderTestResponse
import dev.tribeknows.protocol.ServiceKind
import dev.tribeknows.protocol.ServiceNotes
import dev.tribeknows.protocol.Settings
import dev.tribeknows.protocol.SourceKind
import dev.tribeknows.protocol.TokenUsage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.nio.file.Files
import java.util.Collections
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Модель-заглушка для анализа: сводка на запрос сводки, заметка — на запрос заметки. */
class AnalysisGateway : LlmGateway {
    val prompts: MutableList<String> = Collections.synchronizedList(ArrayList())
    val models: MutableList<ModelSettings> = Collections.synchronizedList(ArrayList())

    override fun chatStream(request: LlmRequest): Flow<LlmEvent> = flow {
        val prompt = request.messages.last().text
        prompts += prompt
        models += request.model
        val answer = when {
            prompt.startsWith("Ниже — часть") -> "### com.example.orders.service\nСценарии заказа.\n- Транзакции на методах (`src/main/java/com/example/orders/service/OrderService.java`)."
            else -> {
                val title = Regex("Напиши заметку «([^»]+)»").find(prompt)!!.groupValues[1]
                "```markdown\n# $title\n\n- Сервисный слой с транзакциями (`src/main/java/com/example/orders/service/OrderService.java`).\n" +
                    "- Обработчик ошибок (`src/main/java/com/example/orders/error/NoSuchHandler.java`).\n```"
            }
        }
        emit(LlmEvent.Delta(answer))
        emit(LlmEvent.Done(TokenUsage(1000, 200), request.model.model))
    }

    override suspend fun test(model: ModelSettings, apiKey: String?) = ProviderTestResponse(true, "ok")
}

class ServiceAnalyzerTest {
    private val local = ModelSettings(ProviderKind.OLLAMA, "gemma3:4b")


    @Test
    fun `analysis writes seven notes with checked references and indexes them`() {
        val root = CodeFilesTest.copyService("shop-orders")
        root.resolve(".git/info").createDirectories()
        val gateway = AnalysisGateway()
        AnalysisFixture(gateway).use { f ->
            val e = f.engine
            e.settings.put(Settings(analysis = local))
            val project = e.registry.createProject("Shop")
            val service = e.registry.createService(project.id, "orders", root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
            f.awaitIdle()

            val estimate = e.analyzer.estimate(service.id)
            assertEquals("ollama:gemma3:4b", estimate.model)
            assertFalse(estimate.cloud)
            assertEquals(null, estimate.blockedReason)
            assertTrue(estimate.files >= 20 && estimate.lines > 300)
            assertEquals(estimate.llmCalls - ServiceNotes.ALL.size, estimate.llmCalls - 7)
            assertTrue(estimate.inputTokens > 1000)

            e.analyzer.start(service.id)
            f.awaitIdle()
            val job = e.sources.recentJobs().first { it.type == JobType.ANALYZE }
            assertEquals(JobState.DONE, job.state, job.current)
            assertEquals(job.total, job.done)
            assertTrue(job.current!!.contains("Заметок: 7"), job.current)
            assertTrue(job.current!!.contains("удалено утверждений с выдуманными ссылками: 7"), job.current)

            val architecture = NoteFiles.notePath(root, "architecture").readText()
            assertTrue(architecture.startsWith("<!-- tribe:generated model=\"ollama:gemma3:4b\""), architecture)
            assertTrue(architecture.contains("# Архитектура"))
            assertTrue(architecture.contains("[`OrderService.java`](../src/main/java/com/example/orders/service/OrderService.java)"))
            assertFalse(architecture.contains("NoSuchHandler"))
            assertFalse(architecture.contains("```markdown"))
            assertTrue(e.analyzer.notes(service.id).filter { it.name in ServiceNotes.ALL }.all { it.status == NoteStatus.GENERATED })
            assertTrue(Files.readString(root.resolve(".git/info/exclude")).contains("/.tribe/"), ".tribe/ исключена из git")

            // Модель получила факты, сводку и контекст для Ollama
            assertTrue(gateway.prompts.any { it.contains("POST /api/v1/orders/{id}/pay → OrderController.pay") })
            assertTrue(gateway.prompts.any { it.contains("Сводки по частям сервиса") && it.contains("Сценарии заказа.") })
            assertTrue(gateway.models.all { it.contextTokens == ServiceAnalyzer.LOCAL_CONTEXT && it.temperature == 0.2 })
            assertFalse(gateway.prompts.any { it.contains("\${DB_PASSWORD}") }, "пароли из конфигурации не уходят модели")
            assertTrue(e.history.usage(project.id).any { it.role == ModelRole.ANALYSIS })

            // Заметки находятся поиском как заметки
            f.awaitIdle()
            val hit = e.search.search("Тестирование сервисный слой", e.search.scopesFor(null, service.id)).hits.firstOrNull { it.link.kind == SourceKind.NOTE }
            assertNotNull(hit)

            // Ручная правка переживает повторный анализ: новая версия — на подтверждение
            val testing = NoteFiles.notePath(root, "testing")
            testing.writeText(testing.readText() + "\n- Свой пункт.\n")
            assertEquals(listOf("testing"), e.analyzer.estimate(service.id).editedNotes)
            e.analyzer.start(service.id, listOf("testing", "architecture"))
            f.awaitIdle()
            assertTrue(testing.readText().contains("Свой пункт."))
            val note = e.analyzer.notes(service.id).first { it.name == "testing" }
            assertEquals(NoteStatus.EDITED, note.status)
            assertNotNull(note.proposedPath)
            e.analyzer.accept(service.id, "testing")
            assertFalse(testing.readText().contains("Свой пункт."))
        }
    }

    @Test
    fun `local only project refuses cloud models`() {
        val root = CodeFilesTest.copyService("shop-billing")
        AnalysisFixture(AnalysisGateway()).use { f ->
            val e = f.engine
            e.settings.put(Settings(chat = ModelSettings(ProviderKind.ANTHROPIC, "claude-sonnet-5-5")))
            val project = e.registry.createProject("Shop")
            val service = e.registry.createService(project.id, "billing", root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
            e.registry.setLocalOnly(project.id, true)
            assertTrue(e.analyzer.estimate(service.id).blockedReason!!.contains("только локальные модели"))
            assertFailsWith<IllegalStateException> { e.analyzer.start(service.id) }
        }
    }

    @Test
    fun `keep notes in git removes the exclusion`() {
        val root = CodeFilesTest.copyService("shop-billing")
        root.resolve(".git/info").createDirectories()
        AnalysisFixture(AnalysisGateway()).use { f ->
            val e = f.engine
            val project = e.registry.createProject("Shop")
            val service = e.registry.createService(project.id, "billing", root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = true)
            val exclude = root.resolve(".git/info/exclude")
            assertTrue(exclude.readText().contains("/.tribe/"))
            e.registry.setKeepNotesInGit(service.id, true)
            assertFalse(exclude.readText().contains("/.tribe/"))
            assertTrue(root.resolve(".tribe/service.yaml").readText().contains("keepNotesInGit: true"))
            e.registry.setKeepNotesInGit(service.id, false)
            assertTrue(exclude.readText().contains("/.tribe/"))
        }
    }
}
