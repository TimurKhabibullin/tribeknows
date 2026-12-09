package dev.tribeknows.engine.agent

import dev.tribeknows.engine.ChatService
import dev.tribeknows.engine.SecretStore
import dev.tribeknows.engine.SettingsStore
import dev.tribeknows.engine.analysis.NoteFiles
import dev.tribeknows.engine.answer.Prompts
import dev.tribeknows.engine.db.Db
import dev.tribeknows.engine.history.HistoryStore
import dev.tribeknows.engine.registry.Registry
import dev.tribeknows.engine.search.SearchService
import dev.tribeknows.llm.LlmEvent
import dev.tribeknows.llm.LlmException
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.llm.LlmRequest
import dev.tribeknows.llm.LlmStep
import dev.tribeknows.llm.LlmToolCall
import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatMode
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.IdeContext
import dev.tribeknows.protocol.LinkStatus
import dev.tribeknows.protocol.ModelRole
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.ServiceNotes
import dev.tribeknows.protocol.TokenUsage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

/** Лимиты одной просьбы (FR-11.5). */
data class AgentLimits(
    val maxSteps: Int = 30,
    /** Входные и выходные токены всех шагов вместе: каждый шаг заново отправляет весь разговор. */
    val maxTokens: Int = 400_000,
    /** Сколько последних результатов инструментов остаются целиком; старые сокращаются ради контекста. */
    val keepResults: Int = 6,
    /** Одинаковый вызов, повторённый столько раз подряд, не выполняется: модель получает ошибку; следующий повтор останавливает агента. */
    val maxRepeats: Int = 3,
)

/**
 * Чат с агентом (FR-11). Сообщение — вопрос или просьба изменить код: вопрос уходит в [ChatService],
 * просьбу выполняет агент. Агент работает в цикле: модель вызывает инструменты [AgentTools], ядро их
 * выполняет и возвращает результат, пока модель не ответит текстом. Правки копятся в [Workspace]
 * и приходят в чат набором изменений; на диск ядро ничего не пишет.
 */
class AgentService(
    private val registry: Registry,
    private val settings: SettingsStore,
    private val secrets: SecretStore,
    private val gateway: LlmGateway,
    private val chat: ChatService,
    private val search: SearchService?,
    private val history: HistoryStore?,
    private val linked: (serviceId: String) -> List<Pair<Service, LinkStatus>> = { emptyList() },
    private val localOnly: (projectId: String?, serviceId: String?) -> Boolean = { _, _ -> false },
    private val limits: AgentLimits = AgentLimits(),
) {
    private val intents = IntentClassifier(gateway)

    /** Ошибки не бросаются наружу, а приходят последним событием [ChatEvent.Error]. */
    fun chat(request: ChatRequest): Flow<ChatEvent> = flow {
        val text = request.messages.lastOrNull { it.role == ChatRole.USER }?.text?.trim().orEmpty()
        // Без проекта и сервиса менять нечего: обычный разговор
        val canChange = request.projectId != null || request.serviceId != null
        val mode = when {
            !canChange || text.isEmpty() -> ChatMode.QUESTION
            request.mode != ChatMode.AUTO -> request.mode
            else -> {
                val model = settings.get().forRole(ModelRole.CHAT)
                val usable = model?.takeIf { it.provider.isLocal || !localOnly(request.projectId, request.serviceId) }
                val decision = intents.classify(text, usable, usable?.let { secrets.apiKey(it.provider) })
                val m = if (decision.intent == Intent.CHANGE) ChatMode.CHANGE else ChatMode.QUESTION
                emit(ChatEvent.Mode(m, decision.byModel))
                m
            }
        }
        if (mode == ChatMode.CHANGE) emitAll(agent(request, text)) else emitAll(chat.chat(request))
    }

    private fun agent(request: ChatRequest, text: String): Flow<ChatEvent> = flow {
        val usage = Usage()
        var model: ModelSettings? = null
        val answer = StringBuilder()
        var chatId: String? = null
        var started: Triple<Service, Workspace, AgentTools>? = null
        val ru = Prompts.isRussian(text)

        // Правки, сделанные до ошибки или остановки, не теряются: они приходят набором, как обычно
        suspend fun FlowCollector<ChatEvent>.finish(m: ModelSettings, h: Service, w: Workspace, t: AgentTools) {
            if (w.hasChanges) {
                val set = withContext(Dispatchers.IO) {
                    w.changes(Db.newId(), title(text), "${m.provider.name.lowercase()}:${m.model}", t::problems)
                }
                emit(ChatEvent.Changes(set))
                answer.append("\n\n").append(AgentPrompts.changesSummary(set.files.map { "${it.action.name.lowercase()} ${it.path}" }, ru))
            }
            chatId?.let { history?.append(it, ChatRole.ASSISTANT, answer.toString().trim()) }
            history?.recordUsage(h.projectId, ModelRole.CODEGEN, m.model, usage.input, usage.output)
        }

        suspend fun FlowCollector<ChatEvent>.failed(message: String) {
            val m = model
            val s = started
            if (m != null && s != null) {
                runCatching { finish(m, s.first, s.second, s.third) }.onFailure { if (it is CancellationException) throw it }
            }
            emit(ChatEvent.Error(message))
        }

        try {
            val configured = settings.get().forRole(ModelRole.CODEGEN) ?: settings.get().forRole(ModelRole.CHAT)
                ?: throw IllegalStateException("Модель не выбрана. Откройте Settings → Tools → TribeKnows и укажите модель генерации.")
            val home = homeService(request)
            if (!configured.provider.isLocal && localOnly(home.projectId, home.id)) {
                throw IllegalStateException("Для проекта включён режим «только локальные модели», а модель генерации — облачная (${configured.provider.name.lowercase()}).")
            }
            model = configured
            chatId = history?.let { h ->
                val id = request.chatId?.takeIf { h.chat(it) != null } ?: h.createChat(home.projectId, text).id
                h.append(id, ChatRole.USER, text)
                emit(ChatEvent.Started(id))
                id
            }
            val w = Workspace(home, registry.services(home.projectId), registry::nestedRoots)
            val stale = withContext(Dispatchers.IO) { w.seed(request.changeSet) }
            val t = AgentTools(w, search, linked, registry::nestedRoots)
            started = Triple(home, w, t)
            val system = withContext(Dispatchers.IO) { systemPrompt(home, w, request.ide, ru) }
            val messages = request.messages.takeLast(MAX_HISTORY).let { list ->
                val previous = request.changeSet?.takeIf { it.serviceId == home.id && it.files.isNotEmpty() }
                    ?.let { cs -> "\n\n" + AgentPrompts.previousChanges(cs.files.map { "${it.action.name.lowercase()} ${it.path}" }, ru) }.orEmpty()
                val staleNote = if (stale.isEmpty()) "" else "\n\n" + AgentPrompts.staleChanges(stale, ru)
                if (list.isEmpty()) list else list.dropLast(1) + ChatMessage(ChatRole.USER, list.last().text + previous + staleNote)
            }
            run(model, w, t, system, messages, usage, answer, ru)
            finish(model, home, w, t)
            emit(ChatEvent.Done(TokenUsage(usage.input, usage.output), model.model))
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmException) {
            failed(describe(e, model))
        } catch (e: Exception) {
            failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Цикл агента: шаг — один вызов модели; вызовы инструментов выполняются и уходят модели. */
    private suspend fun FlowCollector<ChatEvent>.run(
        model: ModelSettings,
        ws: Workspace,
        tools: AgentTools,
        system: String,
        messages: List<ChatMessage>,
        usage: Usage,
        answer: StringBuilder,
        ru: Boolean,
    ) {
        val key = secrets.apiKey(model.provider)
        val steps = ArrayList<LlmStep>()
        var lastCall: String? = null
        var repeats = 0
        var nudged = false
        var lastFailed = false
        for (step in 1..limits.maxSteps) {
            val text = StringBuilder()
            var calls: List<LlmToolCall> = emptyList()
            val request = LlmRequest(model, key, messages, system, tools.definitions, compact(steps))
            gateway.chatStream(request).collect { e ->
                when (e) {
                    is LlmEvent.Delta -> {
                        text.append(e.text)
                        emit(ChatEvent.Delta(e.text))
                    }
                    is LlmEvent.ToolCalls -> calls = e.calls
                    is LlmEvent.Done -> usage.add(e.usage)
                }
            }
            answer.append(text)
            if (calls.isEmpty()) {
                // Маленькие модели пишут правку текстом вместо вызова или сдаются после ошибки инструмента:
                // один раз напоминаем довести дело инструментами
                if (!nudged && !ws.hasChanges && (text.contains("```") || lastFailed)) {
                    nudged = true
                    // Пустое сообщение ассистента часть провайдеров отвергает
                    steps += LlmStep.Assistant(text.toString().ifBlank { "…" }, emptyList())
                    steps += LlmStep.User(AgentPrompts.applyWithTools(ru))
                    emit(ChatEvent.Delta("\n\n"))
                    answer.append("\n\n")
                    continue
                }
                return
            }
            if (text.isNotEmpty()) {
                emit(ChatEvent.Delta("\n\n"))
                answer.append("\n\n")
            }
            // Ответ модели с вызовами и результаты — в том же порядке, что ждёт провайдер
            steps += LlmStep.Assistant(text.toString(), calls)
            for (call in calls) {
                val signature = call.name + call.arguments
                repeats = if (signature == lastCall) repeats + 1 else 1
                lastCall = signature
                // id вызова уникален в пределах просьбы: Ollama и вызовы текстом на каждом шаге начинают с call_0
                val eventId = "$step:${call.id}"
                emit(ChatEvent.ToolCall(eventId, call.name, tools.summary(call)))
                val outcome = if (repeats >= limits.maxRepeats) {
                    ToolOutcome(false, AgentPrompts.repeated(ru))
                } else withContext(Dispatchers.IO) { tools.run(call) }
                emit(ChatEvent.ToolResult(eventId, outcome.ok, outcome.text.lineSequence().first().take(200)))
                lastFailed = !outcome.ok
                steps += LlmStep.ToolResult(call, outcome.text.take(MAX_RESULT_CHARS))
            }
            if (repeats > limits.maxRepeats) return stop(answer, AgentPrompts.loopStop(ru))
            if (usage.total() > limits.maxTokens) return stop(answer, AgentPrompts.tokenStop(limits.maxTokens, ru))
            if (step == limits.maxSteps) return stop(answer, AgentPrompts.stepStop(limits.maxSteps, ru))
        }
    }

    private suspend fun FlowCollector<ChatEvent>.stop(answer: StringBuilder, notice: String) {
        val text = "\n\n_${notice}_"
        emit(ChatEvent.Delta(text))
        answer.append(text)
    }

    /**
     * Старые результаты инструментов сокращаются: маленькой локальной модели не хватает контекста,
     * а прочитанное давно агенту обычно уже не нужно — при необходимости он прочитает снова.
     */
    private fun compact(steps: List<LlmStep>): List<LlmStep> {
        val results = steps.withIndex().filter { it.value is LlmStep.ToolResult }.map { it.index }
        val old = results.dropLast(limits.keepResults).toSet()
        return steps.mapIndexed { i, s ->
            if (i in old && s is LlmStep.ToolResult && s.text.length > SHORT_RESULT) {
                s.copy(text = s.text.take(SHORT_RESULT) + "\n[…сокращено: прочитайте снова, если нужно]")
            } else s
        }
    }

    /** Сервис, в котором агент меняет код: выбранный в чате, файл в редакторе или единственный в проекте. */
    private fun homeService(request: ChatRequest): Service {
        request.serviceId?.let { id -> return registry.service(id) ?: throw IllegalArgumentException("Сервис не найден") }
        val projectId = request.projectId ?: throw IllegalArgumentException("Выберите проект или сервис")
        request.ide?.filePath?.let { path ->
            registry.resolveService(Path.of(path))?.takeIf { it.projectId == projectId }?.let { return it }
        }
        val services = registry.services(projectId)
        return services.singleOrNull()
            ?: throw IllegalArgumentException(
                if (services.isEmpty()) "В проекте нет сервисов: менять нечего"
                else "Выберите в области чата сервис, в котором нужно менять код, или откройте его файл в редакторе",
            )
    }

    private fun systemPrompt(home: Service, ws: Workspace, ide: IdeContext?, ru: Boolean): String {
        val root = ws.root(home)
        val notes = listOf(ServiceNotes.GUIDELINES, ServiceNotes.CODE_STYLE, ServiceNotes.TESTING).mapNotNull { name ->
            NoteFiles.readNote(root, name)?.let { NoteFiles.parse(it).body.trim() }?.takeIf { it.isNotEmpty() }
                ?.let { "${NoteFiles.DIR}/$name.md" to it.take(NOTE_CHARS) }
        }
        val others = ws.services.filter { it.id != home.id }.map { it.name }
        val links = linked(home.id).map { (s, st) -> s.name + if (st == LinkStatus.PROPOSED) " (?)" else "" }
        val ideText = ide?.let { relativeIde(it, root) }?.let { Prompts.ideBlock(it, ru) }.orEmpty()
        // Карта файлов: без неё маленькая модель угадывает пути и сдаётся после первой неудачи
        val files = ws.files(home).filter { it.endsWith(".java") || it.endsWith(".kt") }
        val shown = files.sortedBy { if ("/test/" in it) 1 else 0 }.take(MAP_FILES)
        val map = if (shown.isEmpty()) "" else shown.joinToString("\n") + if (files.size > shown.size) "\n… и ещё ${files.size - shown.size} (${AgentTools.FIND})" else ""
        return AgentPrompts.system(home.name, others, links, notes, map, ideText, ru)
    }

    /** Путь файла из редактора — от корня сервиса, выделение — не больше нескольких тысяч знаков. */
    private fun relativeIde(ide: IdeContext, root: Path): IdeContext {
        val file = runCatching { Path.of(ide.filePath).toAbsolutePath().normalize() }.getOrNull()
        val rel = file?.takeIf { it.startsWith(root) }?.let { root.relativize(it).toString().replace('\\', '/') }
        return ide.copy(displayPath = rel ?: ide.displayPath, selection = ide.selection?.take(MAX_SELECTION_CHARS))
    }

    private fun describe(e: LlmException, model: ModelSettings?): String {
        val m = e.message ?: "Ошибка модели"
        // Ollama отвечает так моделям без инструментов
        return if (m.contains("does not support tools", ignoreCase = true) && model != null) {
            "Модель ${model.model} не умеет вызывать инструменты, а агенту они нужны. Выберите для генерации другую модель (Settings → Tools → TribeKnows): проверка подключения покажет, вызывает ли модель инструменты."
        } else m
    }

    private fun title(text: String) = text.lineSequence().first().trim().let { if (it.length > 80) it.take(77) + "…" else it }

    private class Usage {
        var input = 0
        var output = 0
        fun add(u: TokenUsage?) {
            input += u?.inputTokens ?: 0
            output += u?.outputTokens ?: 0
        }
        fun total() = input + output
    }

    companion object {
        const val MAX_HISTORY = 8
        const val MAX_RESULT_CHARS = 20_000
        const val SHORT_RESULT = 400
        const val NOTE_CHARS = 4_000
        const val MAX_SELECTION_CHARS = 4_000
        const val MAP_FILES = 60
    }
}
