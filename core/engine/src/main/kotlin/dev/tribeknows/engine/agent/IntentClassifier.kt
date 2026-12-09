package dev.tribeknows.engine.agent

import dev.tribeknows.llm.LlmEvent
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.llm.LlmRequest
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.ModelSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout

/** Что хочет пользователь: ответ на вопрос или изменение кода (FR-11.1). */
enum class Intent { QUESTION, CHANGE }

/** Решение и то, кто его принял: правила или модель. */
data class IntentDecision(val intent: Intent, val byModel: Boolean)

/**
 * Вопрос или просьба изменить код. Сначала правила: повелительный глагол изменения в начале фразы —
 * просьба, вопросительное слово или знак вопроса — вопрос. Неясное решает модель одним словом.
 * Без модели и при её ошибке неясное считается вопросом: вопрос никогда не меняет файлы.
 */
class IntentClassifier(private val gateway: LlmGateway) {

    suspend fun classify(text: String, model: ModelSettings?, apiKey: String?): IntentDecision {
        byRules(text)?.let { return IntentDecision(it, byModel = false) }
        if (model == null) return IntentDecision(Intent.QUESTION, byModel = false)
        val intent = try {
            askModel(text, model, apiKey)
        } catch (e: CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) null else throw e
        } catch (_: Exception) {
            null
        }
        return IntentDecision(intent ?: Intent.QUESTION, byModel = intent != null)
    }

    /** Решение по правилам или null, если сообщение неясное. */
    fun byRules(text: String): Intent? {
        val sentences = sentences(text)
        if (sentences.isEmpty()) return null
        val decisions = sentences.map { decide(it) }
        decisions.first()?.let { return it }
        // Первая фраза — описание («Тест падает с NPE»), решает следующая («Почини»)
        if (Intent.CHANGE in decisions) return Intent.CHANGE
        if (Intent.QUESTION in decisions) return Intent.QUESTION
        return null
    }

    private fun decide(sentence: Sentence): Intent? {
        val words = stripFillers(sentence.words).let { w ->
            // «В каком сервисе…», «For which entity…» — решает слово после предлога
            if (w.size > 1 && w[0] in PREPOSITIONS && w[1] in QUESTION_WORDS) w.drop(1) else w
        }
        val first = words.firstOrNull() ?: return null
        // «Нужно ли…», «надо ли…» — вопрос
        if (first in NEED && words.getOrNull(1) == "ли") return Intent.QUESTION
        if (first in NEED) {
            // «Нужно добавить…», «I want to rename…» — просьба; «хочу понять…» — неясно
            val next = words.drop(1).firstOrNull { it !in NEED && it !in FILLER_WORDS }
            return if (next != null && next in CHANGE_VERBS) Intent.CHANGE else null
        }
        if (first in CHANGE_VERBS) {
            // «Напиши, как работает…» — просьба объяснить, а не изменить код
            return if (first in WRITE && words.getOrNull(1) in QUESTION_WORDS) null else Intent.CHANGE
        }
        if (first in QUESTION_VERBS) {
            // «Найди и удали…» — просьба
            val joined = words.zipWithNext().any { (a, b) -> a in AND && b in CHANGE_VERBS }
            return if (joined) Intent.CHANGE else Intent.QUESTION
        }
        if (first in QUESTION_WORDS) return Intent.QUESTION
        if (sentence.question) return Intent.QUESTION
        return null
    }

    private fun stripFillers(words: List<String>): List<String> {
        var rest = words
        while (true) {
            val phrase = FILLER_PHRASES.firstOrNull { p -> rest.size > p.size && rest.subList(0, p.size) == p }
            rest = when {
                phrase != null -> rest.drop(phrase.size)
                // «Можно добавить…?» — просьба, «можно ли…» — вопрос
                rest.size > 1 && rest[0] in FILLER_WORDS && !(rest[0] == "можно" && rest[1] == "ли") -> rest.drop(1)
                else -> return rest
            }
        }
    }

    /** Решение одной модели, без правил; null — модель ответила не по формату. Открыто для стенда. */
    suspend fun askModel(text: String, model: ModelSettings, apiKey: String?): Intent? {
        val request = LlmRequest(
            model.copy(maxOutputTokens = 16, temperature = 0.0),
            apiKey,
            listOf(ChatMessage(ChatRole.USER, "Message:\n\"\"\"\n${text.take(2000)}\n\"\"\"\nAnswer with one word: QUESTION or CHANGE.")),
            system = MODEL_SYSTEM,
        )
        val answer = StringBuilder()
        withTimeout(30_000) {
            gateway.chatStream(request).collect { if (it is LlmEvent.Delta) answer.append(it.text) }
        }
        val a = answer.toString().lowercase()
        val change = a.indexOfAny(listOf("change", "изменени"))
        val question = a.indexOfAny(listOf("question", "вопрос"))
        return when {
            change < 0 && question < 0 -> null
            question < 0 -> Intent.CHANGE
            change < 0 -> Intent.QUESTION
            else -> if (change < question) Intent.CHANGE else Intent.QUESTION
        }
    }

    private class Sentence(val words: List<String>, val question: Boolean)

    private fun sentences(text: String): List<Sentence> {
        // Код в сообщении не читается как текст: в нём свои «удалить» и «add»
        val plain = text.replace(CODE_BLOCK, " ").replace(INLINE_CODE, " code ")
        return SENTENCE_END.split(plain).mapNotNull { chunk ->
            val words = WORD.findAll(chunk.lowercase()).map { it.value.replace('ё', 'е') }.toList()
            if (words.isEmpty()) null else Sentence(words, chunk.trimEnd().endsWith("?"))
        }
    }

    companion object {
        private val CODE_BLOCK = Regex("```.*?(```|$)", RegexOption.DOT_MATCHES_ALL)
        private val INLINE_CODE = Regex("`[^`\n]*`")
        // Точка внутри имени файла («Owner.java») фразу не заканчивает
        private val SENTENCE_END = Regex("(?<=[.!?])\\s+|\\n+")
        private val WORD = Regex("[\\p{L}\\p{N}_]+(?:['’-][\\p{L}]+)*")

        private fun forms(vararg groups: String) = groups.flatMap { it.split(' ') }.toSet()

        /** Глаголы изменения кода: повелительное наклонение, инфинитив и «давай …-им». */
        val CHANGE_VERBS = forms(
            "добавь добавьте добавить добавим",
            "сделай сделайте сделать сделаем",
            "напиши напишите написать напишем допиши допишите дописать",
            "исправь исправьте исправить исправим почини почините починить поправь поправьте поправить",
            "переименуй переименуйте переименовать переименуем",
            "удали удалите удалить удалим убери уберите убрать уберем выпили выпилить",
            "замени замените заменить заменим поменяй поменяйте поменять измени измените изменить",
            "перепиши перепишите переписать отрефактори отрефакторите отрефакторить зарефактори порефактори отрефакторим",
            "вынеси вынесите вынести вынесем перенеси перенесите перенести",
            "создай создайте создать создадим сгенерируй сгенерируйте сгенерировать",
            "реализуй реализуйте реализовать внедри внедрите внедрить",
            "обнови обновите обновить покрой покройте покрыть подключи подключите подключить",
            "оптимизируй оптимизируйте оптимизировать упрости упростите упростить",
            "раздели разделите разделить объедини объедините объединить",
            "внеси внесите внести прокинь прокиньте прокинуть доработай доработайте доработать",
            "настрой настройте настроить сократи сократите сократить",
            "add create write implement fix refactor rename remove delete replace rewrite generate update change",
            "move extract introduce make cover migrate optimize convert split merge simplify drop wire inject bump upgrade",
        )

        val QUESTION_WORDS = forms(
            "что чем чего чему кто кого кому ком кем как какой какая какое какие каким какую каких каком какому какими где куда откуда",
            "почему зачем когда сколько ли разве неужели",
            "what which who whom whose where when why how",
        )

        /** С этих слов начинаются вопросы и просьбы объяснить. */
        val QUESTION_VERBS = forms(
            "объясни объясните расскажи расскажите опиши опишите покажи покажите подскажи подскажите поясни поясните",
            "уточни уточните найди найдите есть существует",
            "explain describe tell show find list summarize is are was were does do did can could should would will has have",
        )

        /** «Нужно», «хочу», «I need to»: что дальше — решает глагол после них. */
        private val NEED = forms(
            "нужно надо необходимо требуется хочу хотим хотелось бы",
            "need needs want wanna i we to i'd like",
        )

        private val PREPOSITIONS = forms("в во на из для у по с о об от к при за in on for at from of to with by")
        private val WRITE = forms("напиши напишите написать write")
        private val AND = forms("и а затем потом and then")

        private val FILLER_WORDS = forms(
            "пожалуйста плиз можешь можете можно попробуй попробуйте давай давайте прошу",
            "please pls kindly",
        )

        private val FILLER_PHRASES = listOf(
            "не мог бы ты", "не могли бы вы", "не могла бы ты", "мог бы ты", "могли бы вы",
            "будь добр", "будьте добры",
            "can you", "could you", "would you", "will you", "can u",
            "i want you to", "i need you to", "i'd like you to", "go ahead and", "let's", "lets",
        ).map { it.split(' ') }

        private const val MODEL_SYSTEM =
            "You sort messages that a developer sends to a coding assistant inside their IDE. " +
                "CHANGE: the developer wants the assistant to write, modify, fix, refactor or delete code or files in their project. " +
                "QUESTION: the developer wants information, an explanation, a review or advice, and no files changed. " +
                "A bug report with no request to fix it is a QUESTION. Answer with exactly one word."
    }
}
