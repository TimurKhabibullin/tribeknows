package dev.tribeknows.engine.agent

import dev.tribeknows.engine.EngineFixture
import dev.tribeknows.llm.LlmEvent
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.llm.LlmRequest
import dev.tribeknows.llm.LlmStep
import dev.tribeknows.llm.LlmToolCall
import dev.tribeknows.protocol.ChangeSet
import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatMode
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.FileAction
import dev.tribeknows.protocol.FileChange
import dev.tribeknows.protocol.GenerationKind
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.ProviderTestResponse
import dev.tribeknows.protocol.ServiceKind
import dev.tribeknows.protocol.Settings
import dev.tribeknows.protocol.TokenUsage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Модель по сценарию: каждый шаг — вызовы инструментов или текст; запросы запоминаются. */
class ToolScriptGateway(private val script: MutableList<(LlmRequest) -> Any>, private val fallback: String = "Готово.") : LlmGateway {
    val requests = mutableListOf<LlmRequest>()
    override fun chatStream(request: LlmRequest): Flow<LlmEvent> = flow {
        requests += request
        // Вопросы и решение «вопрос или просьба» идут без инструментов: им сценарий не нужен
        val reply: Any = if (request.tools.isEmpty()) fallback else script.removeFirstOrNull()?.invoke(request) ?: fallback
        when (reply) {
            is String -> emit(LlmEvent.Delta(reply))
            is LlmToolCall -> emit(LlmEvent.ToolCalls(listOf(reply)))
            is List<*> -> emit(LlmEvent.ToolCalls(reply.filterIsInstance<LlmToolCall>()))
        }
        emit(LlmEvent.Done(TokenUsage(1000, 50), request.model.model))
    }
    override suspend fun test(model: ModelSettings, apiKey: String?) = ProviderTestResponse(true, "ok", toolCalling = true)
}

class AgentServiceTest {
    private val script = mutableListOf<(LlmRequest) -> Any>()
    private val gateway = ToolScriptGateway(script)
    private val f = EngineFixture(llm = gateway, autoIndexCode = false)
    private val e get() = f.engine
    private val root = Files.createTempDirectory("tribe-agent").toRealPath()
    private val owners = root.resolve("owners")
    private val vets = root.resolve("vets")
    private val project = e.registry.createProject("Clinic")

    init {
        write(owners, "src/main/java/clinic/owners/Owner.java", "package clinic.owners;\n\npublic class Owner {\n    private String name;\n    public String getName() { return name; }\n}\n")
        write(
            owners, "src/main/java/clinic/owners/OwnerResource.java",
            "package clinic.owners;\n\npublic class OwnerResource {\n    public Owner find(int id) {\n        return null;\n    }\n}\n",
        )
        write(owners, ".env", "PASSWORD=secret")
        write(vets, "src/main/java/clinic/vets/Vet.java", "package clinic.vets;\n\npublic class Vet { }\n")
        e.settings.put(Settings(chat = MODEL, codegen = MODEL))
    }

    private val ownersService = e.registry.createService(project.id, "owners", owners.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
    private val vetsService = e.registry.createService(project.id, "vets", vets.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)

    @AfterTest
    fun close() = f.close()

    private fun write(service: Path, rel: String, text: String) {
        val p = service.resolve(rel)
        Files.createDirectories(p.parent)
        Files.writeString(p, text)
    }

    private fun call(name: String, args: String, id: String = "c${script.size}") = LlmToolCall(id, name, args)

    private fun ask(text: String, mode: ChatMode = ChatMode.CHANGE, changeSet: ChangeSet? = null, service: String? = ownersService.id) = runBlocking {
        e.agent.chat(ChatRequest(listOf(ChatMessage(ChatRole.USER, text)), projectId = project.id, serviceId = service, mode = mode, changeSet = changeSet)).toList()
    }

    @Test
    fun `the agent reads, edits and proposes a change set without touching the disk`() {
        script += { call("find_files", """{"pattern":"**/OwnerResource.java"}""") }
        script += { call("read_file", """{"path":"src/main/java/clinic/owners/OwnerResource.java"}""") }
        script += {
            call(
                "edit_file",
                """{"path":"src/main/java/clinic/owners/OwnerResource.java","old_text":"        return null;","new_text":"        return new Owner();"}""",
            )
        }
        script += { call("write_file", """{"path":"src/main/java/clinic/owners/OwnerDto.java","content":"package clinic.owners;\n\nimport clinic.owners.Missing;\n\npublic record OwnerDto(String name) { }\n"}""") }
        script += { "Добавил DTO и поправил find." }
        val before = Files.readString(owners.resolve("src/main/java/clinic/owners/OwnerResource.java"))

        val events = ask("Добавь OwnerDto и поправь find")

        assertTrue(events.none { it is ChatEvent.Error }, events.toString())
        assertTrue(events.none { it is ChatEvent.Mode }, "режим задан явно: решения не было")
        assertEquals(4, events.filterIsInstance<ChatEvent.ToolCall>().size)
        val results = events.filterIsInstance<ChatEvent.ToolResult>()
        assertTrue(results.all { it.ok }, results.toString())
        assertEquals("find_files **/OwnerResource.java", events.filterIsInstance<ChatEvent.ToolCall>().first().summary)

        val set = events.filterIsInstance<ChatEvent.Changes>().single().changeSet
        assertEquals(GenerationKind.AGENT, set.kind)
        assertEquals(ownersService.id, set.serviceId)
        val byPath = set.files.associateBy { it.path }
        val resource = byPath.getValue("src/main/java/clinic/owners/OwnerResource.java")
        assertEquals(FileAction.MODIFY, resource.action)
        assertTrue("return new Owner();" in resource.content)
        val dto = byPath.getValue("src/main/java/clinic/owners/OwnerDto.java")
        assertEquals(FileAction.CREATE, dto.action)
        assertTrue(dto.problems.any { "clinic.owners.Missing" in it }, dto.problems.toString())

        // На диске ничего не изменилось (FR-11.3)
        assertEquals(before, Files.readString(owners.resolve("src/main/java/clinic/owners/OwnerResource.java")))
        assertFalse(Files.exists(owners.resolve("src/main/java/clinic/owners/OwnerDto.java")))

        // Результат инструмента ушёл модели следующим шагом, и проверка сообщила о проблеме сразу после записи
        val afterRead = gateway.requests[2].steps.filterIsInstance<LlmStep.ToolResult>().last()
        assertTrue("class OwnerResource" in afterRead.text && "4\t    public Owner find(int id) {" in afterRead.text, afterRead.text)
        val afterWrite = gateway.requests[4].steps.filterIsInstance<LlmStep.ToolResult>().last()
        assertTrue("clinic.owners.Missing" in afterWrite.text, afterWrite.text)

        // Ответ и итог в истории; расход токенов посчитан по всем шагам
        val done = events.last() as ChatEvent.Done
        assertEquals(5000, done.usage?.inputTokens)
        val chatId = (events.first() as ChatEvent.Started).chatId
        val saved = e.history.history(chatId)!!.messages.last().text
        assertTrue("Добавил DTO" in saved && "OwnerDto.java" in saved, saved)
    }

    @Test
    fun `the system prompt carries the service, its neighbours, notes and IDE context`() {
        write(owners, ".tribe/guidelines.md", "---\ngenerated: true\n---\n# Принятые подходы\nКонтроллеры возвращают DTO.\n")
        script += { "Ничего менять не нужно." }
        ask("Сделай так, чтобы контроллеры возвращали DTO")
        val system = gateway.requests.single { it.tools.isNotEmpty() }.system!!
        assertTrue("«owners»" in system && "vets" in system, system)
        assertTrue("Контроллеры возвращают DTO" in system, system)
        assertTrue(gateway.requests.single { it.tools.isNotEmpty() }.tools.map { it.name }.containsAll(listOf("read_file", "edit_file", "search_knowledge")))
    }

    @Test
    fun `auto mode routes questions to the chat and requests to the agent`() {
        val question = ask("Как устроен Owner?", ChatMode.AUTO)
        assertEquals(ChatEvent.Mode(ChatMode.QUESTION, byModel = false), question.first())
        assertTrue(question.none { it is ChatEvent.ToolCall })
        assertTrue(gateway.requests.none { it.tools.isNotEmpty() })

        script += { "Сделано." }
        val request = ask("Добавь поле email в Owner", ChatMode.AUTO)
        assertEquals(ChatEvent.Mode(ChatMode.CHANGE, byModel = false), request.first())
        assertTrue(gateway.requests.any { it.tools.isNotEmpty() })

        // Без проекта и сервиса менять нечего: обычный разговор без решения
        val plain = runBlocking { e.agent.chat(ChatRequest(listOf(ChatMessage(ChatRole.USER, "Добавь тест")), mode = ChatMode.AUTO)).toList() }
        assertTrue(plain.none { it is ChatEvent.Mode || it is ChatEvent.ToolCall }, plain.toString())
    }

    @Test
    fun `tools stay inside the project's services and away from secrets`() {
        script += {
            listOf(
                call("read_file", """{"path":"../vets/src/main/java/clinic/vets/Vet.java"}""", "a"),
                call("read_file", """{"path":".env"}""", "b"),
                call("read_file", """{"path":"src/main/java/clinic/vets/Vet.java","service":"vets"}""", "c"),
                call("write_file", """{"path":"/etc/passwd","content":"x"}""", "d"),
                call("read_file", """{"path":"nope.txt","service":"billing"}""", "e"),
            )
        }
        script += { "Не получилось." }
        val results = ask("Почини всё").filterIsInstance<ChatEvent.ToolResult>().associateBy { it.id.substringAfter(':') }
        assertFalse(results.getValue("a").ok, "выход за корень сервиса")
        assertFalse(results.getValue("b").ok, "файл с секретами")
        assertTrue(results.getValue("c").ok, "чтение другого сервиса проекта")
        assertFalse(results.getValue("d").ok, "запись вне сервиса")
        assertFalse(results.getValue("e").ok, "чужой сервис")
        val secretText = gateway.requests.last().steps.filterIsInstance<LlmStep.ToolResult>().first { it.call.id == "b" }.text
        assertFalse("PASSWORD" in secretText)
    }

    @Test
    fun `the previous change set continues the conversation`() {
        val previous = ChangeSet(
            "prev", ownersService.id, GenerationKind.AGENT, "DTO",
            listOf(FileChange("src/main/java/clinic/owners/OwnerDto.java", owners.resolve("src/main/java/clinic/owners/OwnerDto.java").toString(), FileAction.CREATE, "", "package clinic.owners;\n\npublic record OwnerDto(String name) { }\n")),
        )
        script += { call("read_file", """{"path":"src/main/java/clinic/owners/OwnerDto.java"}""") }
        script += { call("edit_file", """{"path":"src/main/java/clinic/owners/OwnerDto.java","old_text":"String name","new_text":"String name, String email"}""") }
        script += { "Добавил email." }
        val events = ask("А теперь добавь email", changeSet = previous)
        val set = events.filterIsInstance<ChatEvent.Changes>().single().changeSet
        val dto = set.files.single()
        assertEquals(FileAction.CREATE, dto.action, "файл всё ещё новый: на диск его не применяли")
        assertTrue("String name, String email" in dto.content)
        assertTrue("OwnerDto.java" in gateway.requests.first { it.tools.isNotEmpty() }.messages.last().text, "модель знает о прошлых изменениях")
    }

    @Test
    fun `limits stop a looping model and old results are shortened`() {
        val agent = AgentService(e.registry, e.settings, e.secrets, gateway, e.chat, e.search, e.history, limits = AgentLimits(maxSteps = 12, keepResults = 2))
        // Результат чтения длиннее порога сокращения: иначе сокращать нечего
        write(owners, "src/main/java/clinic/owners/Big.java", "package clinic.owners;\n\npublic class Big {\n" + (1..80).joinToString("\n") { "    int field$it;" } + "\n}\n")
        repeat(20) { script += { call("read_file", """{"path":"src/main/java/clinic/owners/Big.java","from_line":${script.size % 50}}""") } }
        val steps = runBlocking {
            agent.chat(ChatRequest(listOf(ChatMessage(ChatRole.USER, "Почини Owner")), serviceId = ownersService.id, mode = ChatMode.CHANGE)).toList()
        }
        assertEquals(12, steps.count { it is ChatEvent.ToolCall })
        assertTrue(steps.filterIsInstance<ChatEvent.Delta>().joinToString("") { it.text }.contains("12 шагов"))
        assertNotNull(steps.last() as? ChatEvent.Done)
        val last = gateway.requests.last().steps.filterIsInstance<LlmStep.ToolResult>()
        assertTrue(last.all { true } && last.size == 11, "результаты всех шагов, кроме последнего, ушли модели")
        assertTrue(last.dropLast(2).all { it.text.length < 600 && "сокращено" in it.text }, "старые результаты сокращены")
        assertTrue(last.takeLast(2).all { it.text.length > 600 }, "последние остаются целиком")

        // Одинаковые вызовы подряд: модель получает ошибку, затем агент останавливается
        script.clear()
        gateway.requests.clear()
        repeat(10) { script += { call("grep", """{"text":"Owner"}""") } }
        val looped = runBlocking {
            agent.chat(ChatRequest(listOf(ChatMessage(ChatRole.USER, "Почини Owner")), serviceId = ownersService.id, mode = ChatMode.CHANGE)).toList()
        }
        assertEquals(4, looped.count { it is ChatEvent.ToolCall })
        assertTrue(looped.filterIsInstance<ChatEvent.Delta>().joinToString("") { it.text }.contains("повторял"))
    }

    @Test
    fun `a provider error keeps the edits made so far and counts the tokens`() {
        script += { call("read_file", """{"path":"src/main/java/clinic/owners/Owner.java"}""") }
        script += { call("write_file", """{"path":"src/main/java/clinic/owners/OwnerDto.java","content":"package clinic.owners;\n\npublic record OwnerDto(String name) { }\n"}""") }
        script += { throw dev.tribeknows.llm.LlmException("Anthropic: 529 overloaded") }
        val events = ask("Добавь OwnerDto")
        val set = events.filterIsInstance<ChatEvent.Changes>().single().changeSet
        assertEquals(listOf("src/main/java/clinic/owners/OwnerDto.java"), set.files.map { it.path })
        assertTrue((events.last() as ChatEvent.Error).message.contains("529"))
        assertTrue(e.history.usage(project.id).isNotEmpty(), "потраченные токены учтены")
    }

    @Test
    fun `a file changed on disk after the previous change set is not rolled back`() {
        val path = "src/main/java/clinic/owners/Owner.java"
        val original = Files.readString(owners.resolve(path))
        val previous = ChangeSet(
            "prev", ownersService.id, GenerationKind.AGENT, "email",
            listOf(FileChange(path, owners.resolve(path).toString(), FileAction.MODIFY, "", original + "// email\n", baseHash = dev.tribeknows.engine.code.CodeIndexer.sha256(original.toByteArray()))),
        )
        // Пользователь поправил файл руками после того набора
        write(owners, path, original + "// ручная правка\n")
        script += { "Готово." }
        val events = ask("Продолжай", changeSet = previous)
        assertTrue(events.none { it is ChatEvent.Changes }, "старая правка не перенесена поверх ручной")
        assertTrue("изменились на диске" in gateway.requests.first { it.tools.isNotEmpty() }.messages.last().text)
    }

    @Test
    fun `notes reached through a symbolic link do not reach the model`() {
        val outside = Files.createTempFile("tribe-secret", ".md")
        Files.writeString(outside, "SSH-PRIVATE-KEY")
        Files.createDirectories(owners.resolve(".tribe"))
        Files.createSymbolicLink(owners.resolve(".tribe/guidelines.md"), outside)
        script += { call("get_note", """{"name":"guidelines"}""") }
        script += { "Готово." }
        ask("Добавь тест")
        val request = gateway.requests.last { it.tools.isNotEmpty() }
        assertFalse("SSH-PRIVATE-KEY" in request.system!!)
        assertTrue(request.steps.filterIsInstance<LlmStep.ToolResult>().none { "SSH-PRIVATE-KEY" in it.text })
        Files.delete(outside)
    }

    @Test
    fun `a nested service is not changed from the enclosing one`() {
        write(owners, "billing/src/main/java/b/Invoice.java", "package b;\npublic class Invoice { }\n")
        e.registry.createService(project.id, "billing", owners.resolve("billing").toString(), ServiceKind.MODULE, writeServiceYaml = false)
        script += { call("write_file", """{"path":"billing/src/main/java/b/Invoice.java","content":"x"}""", "w") }
        script += { "Не вышло." }
        val result = ask("Поправь Invoice").filterIsInstance<ChatEvent.ToolResult>().single()
        assertFalse(result.ok)
        assertTrue("billing" in result.summary, result.summary)
    }

    @Test
    fun `a model without tools gets a clear error, and the service must be known`() {
        val noTools = object : LlmGateway {
            override fun chatStream(request: LlmRequest): Flow<LlmEvent> = flow { throw dev.tribeknows.llm.LlmException("Ollama: registry.ollama.ai/library/gemma3:4b does not support tools") }
            override suspend fun test(model: ModelSettings, apiKey: String?) = ProviderTestResponse(true, "ok")
        }
        val agent = AgentService(e.registry, e.settings, e.secrets, noTools, e.chat, e.search, e.history)
        val events = runBlocking {
            agent.chat(ChatRequest(listOf(ChatMessage(ChatRole.USER, "Добавь тест")), serviceId = ownersService.id, mode = ChatMode.CHANGE)).toList()
        }
        assertTrue((events.last() as ChatEvent.Error).message.contains("не умеет вызывать инструменты"))

        val ambiguous = ask("Добавь тест", service = null).last()
        assertTrue((ambiguous as ChatEvent.Error).message.contains("Выберите"), ambiguous.toString())
    }

    companion object {
        val MODEL = ModelSettings(ProviderKind.OLLAMA, "qwen2.5-coder:7b")
    }
}
