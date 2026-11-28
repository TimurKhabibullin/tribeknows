package dev.tribeknows.engine.code

import dev.tribeknows.engine.EngineFixture
import dev.tribeknows.protocol.JobState
import dev.tribeknows.protocol.JobType
import dev.tribeknows.protocol.ServiceKind
import dev.tribeknows.protocol.SourceKind
import dev.tribeknows.protocol.SymbolKind
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CodeIndexerTest {
    private val serviceRel = "src/main/java/com/example/orders/service/OrderService.java"

    @Test
    fun `service code is indexed on registration and found by search`() {
        val root = CodeFilesTest.copyService("shop-orders")
        root.resolve(".tribe").createDirectories()
        root.resolve(".tribe/guidelines.md").writeText("# Гайдлайны\n\nОшибки API отдаются в формате ProblemDetail.\n")
        EngineFixture().use { f ->
            val e = f.engine
            val project = e.registry.createProject("Shop")
            val service = e.registry.createService(project.id, "orders", root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
            f.awaitIdle()

            val info = e.code.info(service.id)
            assertTrue(info.files >= 20, "файлов: ${info.files}")
            assertEquals(0, info.parseErrors)
            assertEquals(1, info.byKind[SymbolKind.CONTROLLER])
            assertTrue(e.fileStates.get(service.id, ".env") == null, "секреты не индексируются")
            val job = e.sources.recentJobs().first { it.type == JobType.CODE_INDEX }
            assertEquals(JobState.DONE, job.state)
            assertEquals(info.files, job.done)

            val scopes = e.search.scopesFor(null, service.id)
            val hits = e.search.search("OrderNotFoundException заказ не найден", scopes).hits
            val code = hits.first { it.link.kind == SourceKind.CODE }
            assertTrue(code.link.path.startsWith(root.toString()), code.link.path)
            assertNotNull(code.link.lineStart)

            val pay = e.search.search("резервирует оплату в сервисе payments", scopes).hits.take(3).first { it.link.symbol == "OrderService.pay" }
            assertEquals("OrderService.pay", pay.link.symbol)
            assertEquals(SymbolKind.SERVICE, pay.link.symbolKind)
            assertEquals(serviceRel, pay.link.title)
            assertTrue(pay.link.label().startsWith("$serviceRel:"), pay.link.label())

            val note = e.search.search("формат ProblemDetail ошибки API гайдлайны", scopes).hits.first { it.link.kind == SourceKind.NOTE }
            assertEquals(".tribe/guidelines.md", note.link.title)
        }
    }

    @Test
    fun `changed and deleted files are reindexed incrementally`() {
        val root = CodeFilesTest.copyService("shop-orders")
        EngineFixture().use { f ->
            val e = f.engine
            val project = e.registry.createProject("Shop")
            val service = e.registry.createService(project.id, "orders", root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
            f.awaitIdle()
            val before = e.fileStates.all(service.id).associateBy { it.path }
            val calls = f.embeddings.values.sumOf { it.calls }

            val file = root.resolve(serviceRel)
            file.writeText(file.readText().replace("public void cancel(UUID id) {", "public void archiveStaleDrafts() {\n    }\n\n    @Transactional\n    public void cancel(UUID id) {"))
            val controller = root.resolve("src/main/java/com/example/orders/api/OrderController.java")
            Files.delete(controller)
            val jobs = e.code.filesChanged(listOf(file.toString(), controller.toString(), "/somewhere/else/File.java"))
            assertEquals(1, jobs.size, "путь вне сервисов пропускается")
            f.awaitIdle()

            val after = e.fileStates.all(service.id).associateBy { it.path }
            assertNull(after["src/main/java/com/example/orders/api/OrderController.java"])
            assertNotEquals(before.getValue(serviceRel).sha256, after.getValue(serviceRel).sha256)
            val untouched = "src/main/java/com/example/orders/domain/Order.java"
            assertEquals(before.getValue(untouched).indexedAt, after.getValue(untouched).indexedAt, "остальные файлы не переиндексируются")
            assertTrue(f.embeddings.values.sumOf { it.calls } - calls <= 1, "эмбеддинги только для изменённого файла")

            val scopes = e.search.scopesFor(null, service.id)
            assertTrue(e.search.search("archiveStaleDrafts", scopes).hits.any { it.link.symbol == "OrderService.archiveStaleDrafts" })
            assertTrue(e.search.search("OrderController", scopes).hits.none { it.link.title.endsWith("OrderController.java") })
        }
    }

    @Test
    fun `startup reconciles files changed while the core was stopped`() {
        val root = CodeFilesTest.copyService("shop-billing")
        val home = Files.createTempDirectory("tribe-home")
        val serviceId: String
        EngineFixture(home).use { f ->
            val project = f.engine.registry.createProject("Shop")
            serviceId = f.engine.registry.createService(project.id, "billing", root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false).id
            f.awaitIdle()
        }
        root.resolve("src/main/kotlin/com/example/billing/RefundService.kt").writeText(
            "package com.example.billing\n\nimport org.springframework.stereotype.Service\n\n@Service\nclass RefundService {\n    fun refund(invoiceId: String) = invoiceId\n}\n",
        )
        Files.delete(root.resolve("src/main/kotlin/com/example/billing/InvoiceController.kt"))
        EngineFixture(home).use { f ->
            f.awaitIdle()
            val paths = f.engine.fileStates.all(serviceId).map { it.path }
            assertTrue("src/main/kotlin/com/example/billing/RefundService.kt" in paths)
            assertTrue("src/main/kotlin/com/example/billing/InvoiceController.kt" !in paths)
            assertEquals(SymbolKind.SERVICE, f.engine.fileStates.get(serviceId, "src/main/kotlin/com/example/billing/RefundService.kt")!!.kind)
        }
    }

    @Test
    fun `reindex from scratch and service deletion`() {
        val root = CodeFilesTest.copyService("shop-billing")
        EngineFixture().use { f ->
            val e = f.engine
            val project = e.registry.createProject("Shop")
            val service = e.registry.createService(project.id, "billing", root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
            f.awaitIdle()
            val files = e.code.info(service.id).files
            e.code.reindex(service.id)
            f.awaitIdle()
            assertEquals(files, e.code.info(service.id).files)
            e.deleteService(service.id)
            assertEquals(0, e.fileStates.all(service.id).size)
        }
    }
}
