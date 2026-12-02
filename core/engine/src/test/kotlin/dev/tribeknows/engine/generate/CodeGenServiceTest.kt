package dev.tribeknows.engine.generate

import dev.tribeknows.engine.AnalysisFixture
import dev.tribeknows.engine.code.CodeFilesTest
import dev.tribeknows.llm.LlmEvent
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.llm.LlmRequest
import dev.tribeknows.protocol.FileAction
import dev.tribeknows.protocol.FileProblem
import dev.tribeknows.protocol.GenerateEvent
import dev.tribeknows.protocol.GenerateRequest
import dev.tribeknows.protocol.GenerationKind
import dev.tribeknows.protocol.ModelRole
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.ProviderTestResponse
import dev.tribeknows.protocol.ServiceKind
import dev.tribeknows.protocol.Settings
import dev.tribeknows.protocol.TokenUsage
import dev.tribeknows.protocol.UsedSourceKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.Collections
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Модель-заглушка генерации: план — JSON, файл — класс с пакетом из пути и одним импортом. */
class CodeGateway : LlmGateway {
    val prompts: MutableList<String> = Collections.synchronizedList(ArrayList())
    var plan = """[{"path": "src/main/java/com/example/orders/service/OrderArchiver.java", "action": "create", "purpose": "архивация старых заказов"}]"""

    override fun chatStream(request: LlmRequest): Flow<LlmEvent> = flow {
        val prompt = request.messages.last().text
        prompts += prompt
        val answer = if (request.system == GenPrompts.PLAN_SYSTEM) "```json\n$plan\n```" else {
            val path = Regex("(?i)файле? `([^`]+)`").findAll(prompt).last().groupValues[1]
            val pkg = path.substringAfter("java/").substringBeforeLast('/').replace('/', '.')
            val name = path.substringAfterLast('/').substringBefore('.')
            "Вот файл:\n```java\npackage $pkg;\n\nimport com.example.orders.domain.Order;\nimport com.example.orders.domain.Ghost;\n\nclass $name {\n}\n```\nГотово."
        }
        emit(LlmEvent.Delta(answer))
        emit(LlmEvent.Done(TokenUsage(500, 100), request.model.model))
    }

    override suspend fun test(model: ModelSettings, apiKey: String?) = ProviderTestResponse(true, "ok")
}

class CodeGenServiceTest {
    private val local = ModelSettings(ProviderKind.OLLAMA, "qwen2.5-coder:7b")

    private fun service(): java.nio.file.Path {
        val root = CodeFilesTest.copyService("shop-orders")
        root.resolve(".tribe").createDirectories()
        root.resolve(".tribe/testing.md").writeText("# Тестирование\n\nМодульные тесты сервисов — Mockito и AssertJ.\n")
        root.resolve(".tribe/code-style.md").writeText("# Стиль кода\n\nЗависимости — через конструктор (@RequiredArgsConstructor).\n")
        return root
    }

    private fun run(f: dev.tribeknows.engine.EngineFixture, r: GenerateRequest) = runBlocking { f.engine.codegen.generate(r).toList() }

    @Test
    fun `tests for a class follow the service's test style`() {
        val root = service()
        val gateway = CodeGateway()
        AnalysisFixture(gateway).use { f ->
            val e = f.engine
            e.settings.put(Settings(chat = local))
            val p = e.registry.createProject("Shop")
            e.registry.createService(p.id, "orders", root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
            f.awaitIdle()

            val target = root.resolve("src/main/java/com/example/orders/service/OrderMapper.java")
            val events = run(f, GenerateRequest(GenerationKind.TESTS, targetPath = target.toString()))
            assertTrue(events.none { it is GenerateEvent.Error }, events.toString())
            val planned = events.filterIsInstance<GenerateEvent.Planned>().single().files.single()
            assertEquals("src/test/java/com/example/orders/service/OrderMapperTest.java", planned.path)
            assertEquals(FileAction.CREATE, planned.action)

            val set = events.filterIsInstance<GenerateEvent.Done>().single().changeSet
            val file = set.files.single()
            assertTrue(file.content.startsWith("package com.example.orders.service;"), "из ответа берётся только блок кода")
            assertEquals(listOf("Импорт `com.example.orders.domain.Ghost`: такого класса в сервисе нет"), file.problems)
            assertTrue(set.used.any { it.kind == UsedSourceKind.NOTE && it.path == ".tribe/testing.md" })
            assertTrue(set.used.any { it.kind == UsedSourceKind.SAMPLE && it.path.endsWith("OrderServiceTest.java") }, set.used.toString())
            assertTrue(set.used.any { it.kind == UsedSourceKind.TARGET && it.path.endsWith("OrderMapper.java") })

            val prompt = gateway.prompts.single()
            assertTrue(prompt.contains("public interface OrderMapper"), "тестируемый класс целиком")
            assertTrue(prompt.contains("class OrderServiceTest"), "образец теста")
            assertTrue(prompt.contains("Модульные тесты сервисов — Mockito и AssertJ."), "заметка testing.md")
            assertTrue(e.history.usage(p.id).any { it.role == ModelRole.CODEGEN })
            assertTrue(!Files.exists(root.resolve(planned.path)), "на диск ничего не пишется")

            // Для класса, у которого тест уже есть, тест дописывается
            val again = run(f, GenerateRequest(GenerationKind.TESTS, targetPath = root.resolve("src/main/java/com/example/orders/service/OrderService.java").toString(), method = "cancel"))
            val modify = again.filterIsInstance<GenerateEvent.Planned>().single().files.single()
            assertEquals(FileAction.MODIFY, modify.action)
            assertTrue(gateway.prompts.last().contains("## Текущее содержимое `src/test/java/com/example/orders/service/OrderServiceTest.java`"))
            assertTrue(gateway.prompts.last().contains("метода `cancel`"))
        }
    }

    @Test
    fun `crud repeats the layers of the neighbouring entity`() {
        val root = service()
        val gateway = CodeGateway()
        AnalysisFixture(gateway).use { f ->
            val e = f.engine
            e.settings.put(Settings(codegen = local))
            val p = e.registry.createProject("Shop")
            e.registry.createService(p.id, "orders", root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
            f.awaitIdle()

            val events = run(f, GenerateRequest(GenerationKind.CRUD, targetPath = root.resolve("src/main/java/com/example/orders/domain/OrderItem.java").toString()))
            assertTrue(events.none { it is GenerateEvent.Error }, events.toString())
            val ordered = events.filterIsInstance<GenerateEvent.Planned>().single().files.map { it.path }
            assertTrue(ordered.indexOfFirst { it.endsWith("Repository.java") } < ordered.indexOfFirst { it.endsWith("Controller.java") }, ordered.toString())
            val paths = ordered.toSet()
            for (expected in listOf(
                "src/main/java/com/example/orders/domain/OrderItemRepository.java",
                "src/main/java/com/example/orders/service/OrderItemService.java",
                "src/main/java/com/example/orders/service/OrderItemMapper.java",
                "src/main/java/com/example/orders/api/OrderItemController.java",
                "src/test/java/com/example/orders/service/OrderItemServiceTest.java",
                "src/test/java/com/example/orders/api/OrderItemControllerTest.java",
                "src/main/resources/db/migration/V2__create_order_item.sql",
            )) assertTrue(expected in paths, "$expected: $paths")
            val set = events.filterIsInstance<GenerateEvent.Done>().single().changeSet
            // Файлы набора ссылаются друг на друга: проверка учитывает классы, которые создаёт сам набор
            val controllerProblems = set.files.first { it.path.endsWith("OrderItemController.java") }.problems
            assertTrue(controllerProblems.single().contains("Ghost"), controllerProblems.toString())
            val controllerPrompt = gateway.prompts.first { it.contains("Напиши новый файл `src/main/java/com/example/orders/api/OrderItemController.java`") }
            assertTrue(controllerPrompt.contains("## Образец для этого файла") && controllerPrompt.contains("class OrderController"), "образец того же слоя")
            assertTrue(controllerPrompt.contains("## Уже написанные файлы этого набора"), controllerPrompt.takeLast(3000))

            val notEntity = run(f, GenerateRequest(GenerationKind.CRUD, targetPath = root.resolve("src/main/java/com/example/orders/service/OrderService.java").toString()))
            assertTrue((notEntity.last() as GenerateEvent.Error).message.contains("не сущность"))
        }
    }

    @Test
    fun `free request is planned by the model and fixes regenerate files with problems`() {
        val root = service()
        val gateway = CodeGateway()
        AnalysisFixture(gateway).use { f ->
            val e = f.engine
            e.settings.put(Settings(chat = local))
            val p = e.registry.createProject("Shop")
            val s = e.registry.createService(p.id, "orders", root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
            f.awaitIdle()

            gateway.plan = """[{"path": "src/main/java/com/example/orders/service/OrderArchiver.java", "action": "create", "purpose": "архивация"},
                {"path": "../outside/Evil.java", "action": "create", "purpose": "x"},
                {"path": "src/main/java/com/example/orders/service/OrderService.java", "action": "create", "purpose": "вызвать архивацию"}]"""
            val events = run(f, GenerateRequest(GenerationKind.FREE, serviceId = s.id, instruction = "Добавь архивацию заказов старше года"))
            assertTrue(events.none { it is GenerateEvent.Error }, events.toString())
            val plan = events.filterIsInstance<GenerateEvent.Planned>().single().files
            assertEquals(listOf("src/main/java/com/example/orders/service/OrderArchiver.java", "src/main/java/com/example/orders/service/OrderService.java"), plan.map { it.path }, "путь вне сервиса отброшен")
            assertEquals(FileAction.MODIFY, plan[1].action, "существующий файл — изменение, а не создание")
            assertTrue(gateway.prompts.last().contains("## Текущее содержимое `src/main/java/com/example/orders/service/OrderService.java`"))

            val set = events.filterIsInstance<GenerateEvent.Done>().single().changeSet
            val fixed = run(f, GenerateRequest(GenerationKind.FIX, previous = set, problems = listOf(FileProblem(set.files[0].path, 5, "Cannot resolve symbol 'Ghost'"))))
            assertTrue(fixed.none { it is GenerateEvent.Error }, fixed.toString())
            assertTrue(gateway.prompts.any { it.contains("строка 5: Cannot resolve symbol 'Ghost'") })
            assertEquals(2, fixed.filterIsInstance<GenerateEvent.Done>().single().changeSet.files.size, "оба файла с проблемами исправляются")
        }
    }

    @Test
    fun `local only project refuses a cloud generation model`() {
        val root = service()
        AnalysisFixture(CodeGateway()).use { f ->
            val e = f.engine
            e.settings.put(Settings(chat = ModelSettings(ProviderKind.ANTHROPIC, "claude-sonnet-5-5")))
            val p = e.registry.createProject("Shop")
            e.registry.createService(p.id, "orders", root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
            e.registry.setLocalOnly(p.id, true)
            val events = run(f, GenerateRequest(GenerationKind.TESTS, targetPath = root.resolve("src/main/java/com/example/orders/service/OrderMapper.java").toString()))
            assertTrue((events.single() as GenerateEvent.Error).message.contains("только локальные модели"))
        }
    }
}
