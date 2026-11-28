package dev.tribeknows.engine

import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.EmbeddingSettings
import dev.tribeknows.protocol.EmbeddingProviderKind
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.ServiceKind
import dev.tribeknows.protocol.Settings
import dev.tribeknows.protocol.SourceStatus
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class IngestionTest {
    private val f = EngineFixture()
    private val e get() = f.engine
    private val project = e.registry.createProject("Shop")
    private val projectScope = Scope.project(project.id)

    @AfterTest
    fun close() = f.close()

    private fun addAllFormats() {
        val names = listOf("sample.html", "sample.mhtml", "sample.webarchive", "notifications.docx", "oncall.pdf", "guide.md", "notes.txt")
        val r = e.ingestion.add(projectScope, names.map { EngineFixture.FORMATS.resolve(it).toString() })
        assertEquals(names.size, r.queued.size, "rejected=${r.rejected} duplicates=${r.duplicates}")
        f.awaitIdle()
    }

    private fun search(q: String) = e.search.search(q, e.search.scopesFor(project.id, null), limit = 5).hits

    @Test
    fun `all formats are indexed and found with precise locations`() {
        addAllFormats()
        val sources = e.sources.sources(projectScope)
        assertTrue(sources.all { it.status == SourceStatus.READY }, sources.map { "${it.fileName}: ${it.status} ${it.error}" }.toString())
        assertTrue(sources.all { it.chunkCount > 0 })

        val sev = search("эскалация SEV-1 технический директор").first()
        assertEquals("oncall.pdf", sev.link.title)
        assertEquals(2, sev.link.page)

        val dlq = search("notifications.dlq").first()
        assertEquals("notifications.docx", dlq.link.title)
        // Маленькие разделы документа собраны в один фрагмент — ссылка указывает на общий раздел
        assertEquals(listOf("Сервис уведомлений"), dlq.link.headingPath)

        val pagination = search("размер страницы по умолчанию size").first()
        assertEquals("guide.md", pagination.link.title)
        assertEquals("Руководство по API", pagination.link.headingPath.first())
        assertTrue("размер по умолчанию 20" in pagination.text)
        assertNotNull(pagination.link.lineStart)

        // Русская морфология: «возврата платежей» находит «Возврат платежа»
        val refund = search("сроки возврата платежей").first()
        assertTrue("Возврат платежа выполняется" in refund.text, refund.text)
        assertTrue((refund.termCoverage ?: 0.0) >= 0.5, "морфология должна сопоставить формы слов: ${refund.termCoverage}")

        // Ссылка ведёт на копию внутри ~/.tribe, а не на исходный файл
        assertTrue(sev.link.path.startsWith(f.home.toString()))
    }

    @Test
    fun `duplicates are skipped and changed file replaces old version`() {
        val dir = Files.createTempDirectory("tribe-docs")
        val doc = dir.resolve("faq.md")
        Files.writeString(doc, "# FAQ\n\nСтарый ответ: лимит запросов 100 в минуту.\n")
        e.ingestion.add(projectScope, listOf(doc.toString()))
        f.awaitIdle()
        val again = e.ingestion.add(projectScope, listOf(doc.toString()))
        assertEquals(listOf(doc.toString()), again.duplicates)
        assertEquals(null, again.job)

        Files.writeString(doc, "# FAQ\n\nНовый ответ: лимит запросов 500 в минуту.\n")
        val replaced = e.ingestion.add(projectScope, listOf(doc.toString()))
        assertEquals(1, replaced.queued.size)
        f.awaitIdle()
        assertEquals(1, e.sources.sources(projectScope).size)
        val text = search("лимит запросов в минуту").joinToString { it.text }
        assertTrue("500" in text && "100" !in text, text)
    }

    @Test
    fun `unsupported and missing files are rejected with a reason`() {
        val bad = Files.createTempFile("tribe", ".xlsx")
        val r = e.ingestion.add(projectScope, listOf(bad.toString(), "/no/such/file.pdf"))
        assertEquals(2, r.rejected.size)
        assertTrue("Формат" in r.rejected[0].reason)
    }

    @Test
    fun `broken file fails alone and others are indexed`() {
        val dir = Files.createTempDirectory("tribe-docs")
        Files.write(dir.resolve("broken.pdf"), "это не pdf".toByteArray())
        Files.copy(EngineFixture.FORMATS.resolve("guide.md"), dir.resolve("guide.md"))
        val r = e.ingestion.add(projectScope, listOf(dir.toString()))
        assertEquals(2, r.queued.size, "папка раскрывается в файлы")
        f.awaitIdle()
        val byName = e.sources.sources(projectScope).associateBy { it.fileName }
        assertEquals(SourceStatus.FAILED, byName.getValue("broken.pdf").status)
        assertNotNull(byName.getValue("broken.pdf").error)
        assertEquals(SourceStatus.READY, byName.getValue("guide.md").status)
        val job = assertNotNull(e.sources.job(r.job!!.id))
        assertEquals(1, job.done)
        assertEquals(1, job.failed)
    }

    @Test
    fun `delete move and project removal clean up the index`() {
        val repo = Files.createTempDirectory("tribe-repo")
        val service = e.registry.createService(project.id, "payments", repo.toString(), ServiceKind.REPOSITORY)
        e.ingestion.add(projectScope, listOf(EngineFixture.FORMATS.resolve("oncall.pdf").toString(), EngineFixture.FORMATS.resolve("guide.md").toString()))
        f.awaitIdle()
        val pdf = e.sources.sources(projectScope).first { it.fileName == "oncall.pdf" }

        e.ingestion.move(pdf.id, Scope.service(service.id))
        f.awaitIdle()
        val moved = assertNotNull(e.sources.source(pdf.id))
        assertEquals(Scope.service(service.id), moved.scope)
        assertEquals(SourceStatus.READY, moved.status)
        assertEquals(Scope.service(service.id), search("SEV-1 эскалация").first().scope)
        assertEquals("payments", search("SEV-1 эскалация").first().link.serviceName)

        val md = e.sources.sources(projectScope).single()
        e.ingestion.delete(md.id)
        assertTrue(search("пагинация size page").none { it.link.title == "guide.md" })
        assertFalse(Files.exists(java.nio.file.Path.of(md.storedPath)))

        e.deleteProject(project.id)
        assertFalse(Files.exists(e.paths.scopeDir(projectScope)))
        assertFalse(Files.exists(e.paths.scopeDir(Scope.service(service.id))))
        assertTrue(e.sources.sources().isEmpty())
    }

    @Test
    fun `changing the embedding model requires a rebuild`() {
        e.ingestion.add(projectScope, listOf(EngineFixture.FORMATS.resolve("guide.md").toString()))
        f.awaitIdle()
        e.settings.put(Settings(embeddings = EmbeddingSettings(EmbeddingProviderKind.OLLAMA, "bge-m3")))
        val info = e.indexInfo().single { it.scope == projectScope }
        assertTrue(info.needsRebuild)
        assertEquals("local:multilingual-e5-small", info.embeddingModel)

        // Новый документ в старый индекс не пишется
        e.ingestion.add(projectScope, listOf(EngineFixture.FORMATS.resolve("notes.txt").toString()))
        f.awaitIdle()
        val notes = e.sources.sources(projectScope).first { it.fileName == "notes.txt" }
        assertEquals(SourceStatus.FAILED, notes.status)
        assertTrue("пересборк" in notes.error!!)

        // Полнотекстовый поиск продолжает работать по старому индексу
        assertTrue(search("пагинация").isNotEmpty())

        e.ingestion.rebuild(listOf(projectScope))
        f.awaitIdle()
        val after = e.indexInfo().single { it.scope == projectScope }
        assertFalse(after.needsRebuild)
        assertEquals("ollama:bge-m3", after.embeddingModel)
        assertTrue(e.sources.sources(projectScope).all { it.status == SourceStatus.READY })
    }

    @Test
    fun `unfinished uploads continue after restart`() {
        e.ingestion.pause()
        e.ingestion.add(projectScope, listOf(EngineFixture.FORMATS.resolve("guide.md").toString(), EngineFixture.FORMATS.resolve("notes.txt").toString()))
        Thread.sleep(200)
        assertTrue(e.sources.sources(projectScope).all { it.status == SourceStatus.QUEUED })
        f.close()

        EngineFixture(home = f.home).use { restarted ->
            restarted.awaitIdle()
            assertTrue(restarted.engine.sources.sources(projectScope).all { it.status == SourceStatus.READY })
        }
    }

    @Test
    fun `grounded answer cites fragments and flags invented numbers`() = runBlocking {
        e.settings.put(Settings(chat = ModelSettings(ProviderKind.OLLAMA, "qwen3")))
        addAllFormats()
        f.gateway.answer = "Возврат занимает пять рабочих дней [1]. Подробности в регламенте [9]."
        val events = e.chat.chat(ChatRequest(listOf(ChatMessage(ChatRole.USER, "Сколько длится возврат платежа?")), projectId = project.id)).toList()

        val started = assertIs<ChatEvent.Started>(events.first())
        assertTrue(events.any { it is ChatEvent.Retrieved && it.fragments > 0 })
        val citations = events.filterIsInstance<ChatEvent.Citations>().single()
        assertEquals(listOf(1), citations.citations.map { it.number })
        assertEquals(listOf(9), citations.invalid)
        assertIs<ChatEvent.Done>(events.last())

        // Модели переданы пронумерованные фрагменты и правила цитирования
        val sent = f.gateway.requests.last()
        assertTrue("[1]" in sent.messages.last().text && "Ответь на вопрос по фрагментам выше: Сколько длится возврат платежа?" in sent.messages.last().text)
        assertTrue("квадратных скобках" in sent.system!!)

        val history = assertNotNull(e.history.history(started.chatId))
        assertEquals(listOf(ChatRole.USER, ChatRole.ASSISTANT), history.messages.map { it.role })
        assertEquals(1, history.messages.last().citations.size)
        assertEquals(20, e.history.usage(project.id).single().outputTokens)
    }

    @Test
    fun `question outside the knowledge base is refused without calling the model`() = runBlocking {
        e.settings.put(Settings(chat = ModelSettings(ProviderKind.OLLAMA, "qwen3")))
        addAllFormats()
        val before = f.gateway.requests.size
        val events = e.chat.chat(ChatRequest(listOf(ChatMessage(ChatRole.USER, "Какая погода в Париже?")), projectId = project.id)).toList()
        val text = events.filterIsInstance<ChatEvent.Delta>().joinToString("") { it.text }
        assertTrue("нет информации" in text, text)
        assertEquals(before, f.gateway.requests.size, "модель не вызывается")

        val english = e.chat.chat(ChatRequest(listOf(ChatMessage(ChatRole.USER, "What is the weather in Paris?")), projectId = project.id)).toList()
        assertTrue("no information" in english.filterIsInstance<ChatEvent.Delta>().joinToString("") { it.text })
    }

    @Test
    fun `follow up question is rewritten using the dialog`() = runBlocking {
        e.settings.put(Settings(chat = ModelSettings(ProviderKind.OLLAMA, "qwen3")))
        addAllFormats()
        f.gateway.answer = "Как отменить возврат платежа?"
        e.chat.chat(ChatRequest(listOf(
            ChatMessage(ChatRole.USER, "Сколько длится возврат платежа?"),
            ChatMessage(ChatRole.ASSISTANT, "Пять рабочих дней [1]."),
            ChatMessage(ChatRole.USER, "А как его отменить?"),
        ), projectId = project.id)).toList()
        val rewrite = f.gateway.requests[f.gateway.requests.size - 2]
        assertTrue("Последний вопрос: А как его отменить?" in rewrite.messages.single().text)
        assertTrue("фрагментам выше: А как его отменить?" in f.gateway.requests.last().messages.last().text)
    }
}
