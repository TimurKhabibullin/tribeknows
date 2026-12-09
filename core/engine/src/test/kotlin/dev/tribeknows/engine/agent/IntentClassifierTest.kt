package dev.tribeknows.engine.agent

import dev.tribeknows.engine.ScriptedGateway
import dev.tribeknows.llm.LlmEvent
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.llm.LlmRequest
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.ProviderTestResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IntentClassifierTest {
    private val gateway = ScriptedGateway("CHANGE")
    private val classifier = IntentClassifier(gateway)
    private val model = ModelSettings(ProviderKind.OLLAMA, "m")

    @Test
    fun `imperatives and polite requests are changes`() {
        for (text in listOf(
            "Добавь эндпоинт удаления владельца",
            "можешь, пожалуйста, переименовать метод?",
            "Не могли бы вы покрыть тестами VetResource",
            "Хотелось бы добавить пагинацию",
            "Найди и удали неиспользуемые импорты",
            "Сделай как в PetResource",
            "please refactor OwnerResource",
            "Could you write tests for VisitResource?",
            "I'd like to rename the Pet entity",
        )) assertEquals(Intent.CHANGE, classifier.byRules(text), text)
    }

    @Test
    fun `questions, explanations and how-to are questions`() {
        for (text in listOf(
            "Как хранятся специальности ветеринаров?",
            "Объясни, как работает circuit breaker",
            "Можно ли удалить владельца с питомцами?",
            "Нужно ли добавлять миграцию?",
            "В каком сервисе живёт Vet",
            "Этот метод потокобезопасен?",
            "Can I add a field without a migration?",
            "Why does the gateway call genai-service",
        )) assertEquals(Intent.QUESTION, classifier.byRules(text), text)
    }

    @Test
    fun `a description followed by a request is a change`() {
        assertEquals(Intent.CHANGE, classifier.byRules("Тест OwnerResourceTest падает с NPE. Почини"))
        assertEquals(Intent.CHANGE, classifier.byRules("В OwnerResource нет обработки 404.\nДобавь"))
    }

    @Test
    fun `code in the message is not read as words and a dot in a file name does not end the sentence`() {
        assertEquals(Intent.QUESTION, classifier.byRules("Что делает этот код?\n```java\nrepository.delete(owner); // удали\n```"))
        assertEquals(Intent.QUESTION, classifier.byRules("Что делает `remove()` в Owner.java?"))
        assertEquals(Intent.CHANGE, classifier.byRules("Исправь ошибку в PetResource.java"))
    }

    @Test
    fun `unclear messages are left to the model`() {
        assertNull(classifier.byRules("Напиши, как запустить проект"))
        assertNull(classifier.byRules("Хочу понять, как связаны сервисы"))
        assertNull(classifier.byRules("Тест падает с NPE"))
    }

    @Test
    fun `the model decides unclear messages, and without a model or on its failure the answer is a question`() = runBlocking {
        val decided = classifier.classify("Тест падает с NPE", model, null)
        assertEquals(IntentDecision(Intent.CHANGE, byModel = true), decided)
        assertTrue(gateway.requests.single().model.maxOutputTokens!! <= 16)

        gateway.requests.clear()
        assertEquals(IntentDecision(Intent.CHANGE, byModel = false), classifier.classify("Добавь тест", model, null))
        assertTrue(gateway.requests.isEmpty(), "ясное сообщение решается без модели")

        assertEquals(Intent.QUESTION, classifier.classify("Тест падает с NPE", null, null).intent)
        gateway.answer = "Не знаю"
        assertEquals(IntentDecision(Intent.QUESTION, byModel = false), classifier.classify("Тест падает с NPE", model, null))
        val failing = IntentClassifier(object : LlmGateway {
            override fun chatStream(request: LlmRequest): Flow<LlmEvent> = flow { error("нет связи") }
            override suspend fun test(model: ModelSettings, apiKey: String?) = ProviderTestResponse(false, "")
        })
        assertEquals(Intent.QUESTION, failing.classify("Тест падает с NPE", model, null).intent)
    }

    @Test
    fun `rules never contradict the labelled bench`() {
        val file = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .map { it.resolve("testdata/eval/intents.tsv") }.first { Files.exists(it) }
        val cases = Files.readAllLines(file).filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('\t', limit = 2) }
        val wrong = cases.filter { (label, text) -> classifier.byRules(text)?.let { it.name != label } ?: false }
        assertTrue(wrong.isEmpty(), "правила ошиблись: $wrong")
        val undecided = cases.count { classifier.byRules(it[1]) == null }
        assertFalse(undecided > cases.size / 10, "правила оставили модели $undecided сообщений из ${cases.size}")
    }
}
