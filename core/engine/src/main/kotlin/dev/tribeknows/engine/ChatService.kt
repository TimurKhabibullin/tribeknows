package dev.tribeknows.engine

import dev.tribeknows.engine.answer.Prompts
import dev.tribeknows.engine.history.HistoryStore
import dev.tribeknows.engine.search.SearchService
import dev.tribeknows.llm.LlmEvent
import dev.tribeknows.llm.LlmException
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.llm.LlmRequest
import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.Citation
import dev.tribeknows.protocol.ModelRole
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderTestResponse
import dev.tribeknows.protocol.SearchHit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList

/**
 * Диалог с моделью. С проектом в запросе ответ строится по базе знаний со ссылками (FR-6.1, 6.2),
 * без проекта — обычный разговор с моделью.
 */
class ChatService(
    private val settings: SettingsStore,
    private val secrets: SecretStore,
    private val gateway: LlmGateway,
    private val search: SearchService? = null,
    private val history: HistoryStore? = null,
    /** Порог косинусной близости, ниже которого найденное считается нерелевантным. */
    private val relevanceThreshold: (String) -> Double = ::defaultThreshold,
    /** Запрещены ли облачные модели для проекта или сервиса запроса (FR-9.5). */
    private val localOnly: (projectId: String?, serviceId: String?) -> Boolean = { _, _ -> false },
) {
    /** Ошибки не бросаются наружу, а приходят последним событием [ChatEvent.Error]. */
    fun chat(request: ChatRequest): Flow<ChatEvent> = flow {
        val model = settings.get().forRole(request.role)
        if (model == null) {
            emit(ChatEvent.Error("Модель не выбрана. Откройте Settings → Tools → TribeKnows и укажите провайдера и модель."))
            return@flow
        }
        if (!model.provider.isLocal && localOnly(request.projectId, request.serviceId)) {
            emit(ChatEvent.Error("Для проекта включён режим «только локальные модели», а выбрана облачная модель (${model.provider.name.lowercase()}). Выберите локальную модель или отключите режим."))
            return@flow
        }
        val question = request.messages.lastOrNull { it.role == ChatRole.USER }?.text?.trim()
        if (question.isNullOrEmpty()) {
            emit(ChatEvent.Error("Пустой запрос"))
            return@flow
        }
        val chatId = history?.let { h ->
            val id = request.chatId?.takeIf { h.chat(it) != null } ?: h.createChat(request.projectId, question).id
            h.append(id, ChatRole.USER, question)
            emit(ChatEvent.Started(id))
            id
        }
        try {
            if (request.projectId != null || request.serviceId != null) grounded(request, model, question, chatId)
            else plain(request, model, chatId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: LlmException) {
            emit(ChatEvent.Error(e.message ?: "Ошибка модели"))
        } catch (e: Exception) {
            emit(ChatEvent.Error(e.message ?: e.javaClass.simpleName))
        }
    }

    private suspend fun FlowCollector<ChatEvent>.plain(request: ChatRequest, model: ModelSettings, chatId: String?) {
        val answer = StringBuilder()
        val messages = trimHistory(request.messages).let { list ->
            val ide = Prompts.ideBlock(request.ide, Prompts.isRussian(list.last().text))
            if (ide.isEmpty()) list else list.dropLast(1) + ChatMessage(ChatRole.USER, ide + list.last().text)
        }
        stream(LlmRequest(model, key(model), messages, Prompts.PLAIN_SYSTEM), answer, request, model)
        chatId?.let { history?.append(it, ChatRole.ASSISTANT, answer.toString()) }
    }

    private suspend fun FlowCollector<ChatEvent>.grounded(request: ChatRequest, model: ModelSettings, question: String, chatId: String?) {
        val search = this@ChatService.search ?: throw IllegalStateException("Поиск недоступен")
        val scopes = search.scopesFor(request.projectId, request.serviceId, serviceOnly = request.serviceOnly)
        val standalone = standaloneQuestion(request, model, question)
        val ide = request.ide
        val selection = ide?.selection?.takeIf { it.isNotBlank() }
        // Выделенный код и символ под курсором уточняют поиск: «что делает этот метод?» сам по себе ни о чём
        // Целый файл, взятый автоматически, поиск размывает: ищем по вопросу и символу
        val query = listOfNotNull(standalone, ide?.symbol, selection?.takeIf { ide?.autoSelected != true }?.take(400)).joinToString("\n")
        val result = search.search(query, scopes, limit = FRAGMENTS)
        val threshold = relevanceThreshold(settings.get().embeddings.id)
        // Выделение — первый фрагмент: модель видит, о чём спрашивают, и может на него сослаться
        val selected = if (ide != null && selection != null) listOf(selectionHit(ide, selection, scopes.firstOrNull()?.scope)) else emptyList()
        // Код из редактора уже отвечает на «что это»: из базы берутся только фрагменты, где есть слова вопроса,
        // иначе близкие по смыслу, но чужие документы (другой проект в области) попадают в ответ
        val fromBase = relevantHits(result, threshold).let { hits ->
            if (selected.isEmpty()) hits else hits.filter { (it.termCoverage ?: 0.0) >= MIN_TERM_COVERAGE }
        }
        val relevant = selected + fromBase.filter { h -> selected.none { overlaps(it, h) } }

        if (relevant.isEmpty()) {
            // Отказ до вызова модели: ничего похожего не найдено (FR-6.2)
            val text = if (result.hits.isEmpty() && result.bestSimilarity == null) Prompts.emptyBase(question) else Prompts.refusal(question)
            emit(ChatEvent.Retrieved(0, scopes.map { it.scope.toString() }))
            emit(ChatEvent.Delta(text))
            emit(ChatEvent.Done(null, null))
            chatId?.let { history?.append(it, ChatRole.ASSISTANT, text) }
            return
        }
        val fragments = fitBudget(relevant)
        emit(ChatEvent.Retrieved(fragments.size, scopes.map { it.scope.toString() }))

        val messages = trimHistory(request.messages.dropLast(1)) + ChatMessage(ChatRole.USER, Prompts.groundedUser(question, fragments))
        val answer = StringBuilder()
        stream(LlmRequest(model, key(model), messages, Prompts.groundedSystem(question)), answer, request, model, beforeDone = {
            val (citations, invalid) = citations(answer.toString(), fragments)
            emit(ChatEvent.Citations(citations, invalid))
            chatId?.let { history?.append(it, ChatRole.ASSISTANT, answer.toString(), citations) }
        })
    }

    /** Потоковая передача ответа; [beforeDone] выполняется после текста и до события завершения. */
    private suspend fun FlowCollector<ChatEvent>.stream(
        llm: LlmRequest,
        answer: StringBuilder,
        request: ChatRequest,
        model: ModelSettings,
        beforeDone: suspend FlowCollector<ChatEvent>.() -> Unit = {},
    ) {
        var done: LlmEvent.Done? = null
        gateway.chatStream(llm).collect { event ->
            when (event) {
                is LlmEvent.Delta -> {
                    answer.append(event.text)
                    emit(ChatEvent.Delta(event.text))
                }
                is LlmEvent.Done -> done = event
                // Инструменты в этом запросе не передаются
                is LlmEvent.ToolCalls -> Unit
            }
        }
        beforeDone()
        history?.recordUsage(request.projectId, request.role, done?.model ?: model.model, done?.usage?.inputTokens, done?.usage?.outputTokens)
        emit(ChatEvent.Done(done?.usage, done?.model))
    }

    /** Вопрос с учётом диалога: «а как его отменить?» → «как отменить возврат платежа?». */
    private suspend fun standaloneQuestion(request: ChatRequest, model: ModelSettings, question: String): String {
        val previous = request.messages.dropLast(1)
        if (previous.none { it.role == ChatRole.ASSISTANT }) return question
        val dialog = trimHistory(previous).joinToString("\n") { "${if (it.role == ChatRole.USER) "Пользователь" else "Ассистент"}: ${it.text.take(600)}" }
        val rewrite = runCatching {
            gateway.chatStream(LlmRequest(model.copy(maxOutputTokens = 200), key(model),
                listOf(ChatMessage(ChatRole.USER, "Диалог:\n$dialog\n\nПоследний вопрос: $question")), Prompts.rewriteSystem()))
                .toList().filterIsInstance<LlmEvent.Delta>().joinToString("") { it.text }.trim()
        }.getOrNull()
        return rewrite?.takeIf { it.isNotBlank() && it.length < 500 } ?: question
    }

    private fun selectionHit(ide: dev.tribeknows.protocol.IdeContext, selection: String, scope: dev.tribeknows.protocol.Scope?) = SearchHit(
        chunkId = "ide",
        scope = scope ?: dev.tribeknows.protocol.Scope.project(""),
        link = dev.tribeknows.protocol.SourceLink(
            kind = dev.tribeknows.protocol.SourceKind.CODE,
            sourceId = "ide",
            path = ide.filePath,
            title = ide.displayPath,
            lineStart = ide.selectionStartLine,
            lineEnd = ide.selectionEndLine,
            symbol = ide.symbol,
        ),
        text = selection.take(MAX_SELECTION_CHARS),
        score = 1.0,
    )

    /** Найденный фрагмент того же файла, что и выделение, и пересекающийся с ним, — дубль. */
    private fun overlaps(a: SearchHit, b: SearchHit): Boolean {
        if (a.link.path != b.link.path) return false
        val (s1, e1) = (a.link.lineStart ?: return false) to (a.link.lineEnd ?: a.link.lineStart!!)
        val (s2, e2) = (b.link.lineStart ?: return false) to (b.link.lineEnd ?: b.link.lineStart!!)
        return s1 <= e2 && s2 <= e1
    }

    private fun fitBudget(hits: List<SearchHit>): List<SearchHit> {
        var used = 0
        return hits.takeWhile { h ->
            used += h.text.length
            used <= MAX_CONTEXT_CHARS || h === hits.first()
        }
    }

    private fun trimHistory(messages: List<ChatMessage>): List<ChatMessage> = messages.takeLast(MAX_HISTORY)

    private fun key(model: ModelSettings) = secrets.apiKey(model.provider)

    /** Проверка подключения. [apiKey] позволяет проверить ещё не сохранённый ключ; он нигде не запоминается. */
    suspend fun testProvider(model: ModelSettings, apiKey: String? = null): ProviderTestResponse =
        gateway.test(model, apiKey?.takeIf { it.isNotBlank() } ?: secrets.apiKey(model.provider))

    companion object {
        const val FRAGMENTS = 6
        const val MAX_CONTEXT_CHARS = 14_000
        const val MAX_HISTORY = 8
        const val MAX_SELECTION_CHARS = 12_000
        const val MIN_TERM_COVERAGE = 0.5
        private val CITATION = Regex("""\[(\d{1,3}(?:\s*[,;]\s*\d{1,3})*)]""")

        /** Найденное считается относящимся к вопросу, если близко по смыслу или содержит большую часть его слов. */
        fun relevantHits(result: dev.tribeknows.engine.search.SearchResult, threshold: Double): List<SearchHit> =
            if ((result.bestSimilarity ?: 0.0) >= threshold) result.hits
            else result.hits.filter { (it.termCoverage ?: 0.0) >= MIN_TERM_COVERAGE }

        /** Номера источников из ответа: существующие превращаются в ссылки, остальные отмечаются как неверные. */
        fun citations(answer: String, fragments: List<SearchHit>): Pair<List<Citation>, List<Int>> {
            val numbers = CITATION.findAll(answer).flatMap { m -> m.groupValues[1].split(',', ';').mapNotNull { it.trim().toIntOrNull() } }.distinct().toList()
            val valid = numbers.filter { it in 1..fragments.size }.sorted()
            return valid.map { Citation(it, fragments[it - 1].link) } to numbers.filterNot { it in 1..fragments.size }
        }

        /**
         * У моделей e5 близость даже несвязанных текстов высокая, поэтому порог выше.
         * Значения подобраны на стенде eval так, чтобы вопросы из базы не отклонялись (docs/adr/0007).
         * Вопросы вне базы, прошедшие порог, отсекает инструкция модели — второй уровень защиты.
         */
        fun defaultThreshold(modelId: String): Double = when {
            modelId.endsWith("multilingual-e5-small") -> 0.78
            modelId.endsWith("multilingual-e5-base") -> 0.77
            "e5" in modelId -> 0.78
            else -> 0.35
        }
    }
}
