package dev.tribeknows.engine.answer

import dev.tribeknows.protocol.IdeContext
import dev.tribeknows.protocol.SearchHit

/** Тексты запросов к модели. Язык ответа — язык вопроса (FR-6.7). */
object Prompts {
    fun isRussian(text: String): Boolean {
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return true
        return letters.count { it in 'а'..'я' || it in 'А'..'Я' || it == 'ё' || it == 'Ё' }.toDouble() / letters.length > 0.3
    }

    const val PLAIN_SYSTEM =
        "Ты TribeKnows — помощник разработчика внутри IntelliJ IDEA. " +
            "Отвечай кратко и по делу, на языке вопроса. Код оформляй блоками Markdown."

    /** Инструкция на языке вопроса: маленькие модели отвечают на языке инструкции, а не вопроса. */
    fun groundedSystem(question: String): String = if (isRussian(question)) """
        Ты TribeKnows — помощник разработчика. Отвечай только по пронумерованным фрагментам из базы знаний проекта.

        Правила:
        1. Каждое утверждение подкрепляй номером фрагмента в квадратных скобках сразу после утверждения: [1] или [2][3]. Не перечисляй номера в начале ответа.
        2. Указывай только те фрагменты, из которых взято утверждение. Используй только данные тебе номера, не придумывай источники.
        3. Если во фрагментах нет ответа, прямо скажи, что в базе знаний этого нет, и не додумывай. Общие знания не выдавай за данные проекта.
        4. Отвечай по-русски, кратко и по делу; код оформляй блоками Markdown.
    """.trimIndent() else """
        You are TribeKnows, a developer assistant. Answer only from the numbered fragments of the project knowledge base.

        Rules:
        1. Support every statement with the fragment number in square brackets right after it: [1] or [2][3]. Do not list numbers at the start of the answer.
        2. Cite only the fragments the statement comes from. Use only the numbers given to you; never invent sources.
        3. If the fragments do not contain the answer, say plainly that the knowledge base does not have it, and do not guess. Do not present general knowledge as project facts.
        4. Answer in English, briefly and to the point; format code as Markdown blocks.
    """.trimIndent()

    fun groundedUser(question: String, hits: List<SearchHit>): String = buildString {
        val ru = isRussian(question)
        appendLine(if (ru) "Фрагменты из базы знаний:" else "Knowledge base fragments:")
        appendLine()
        hits.forEachIndexed { i, h ->
            append("[").append(i + 1).append("] ").append(h.link.label())
            h.link.serviceName?.let { append(if (ru) " (сервис " else " (service ").append(it).append(")") }
            appendLine()
            appendLine(h.text.trim())
            appendLine()
        }
        // Вопрос и главное правило — в конце: небольшие модели сильнее всего слушаются последних строк запроса
        appendLine(
            if (ru) "Ответь на вопрос по фрагментам выше: $question\nПосле каждого утверждения поставь номер фрагмента, из которого оно взято, например [2]."
            else "Answer the question using the fragments above: $question\nAfter each statement put the number of the fragment it comes from, for example [2].",
        )
    }

    /** Контекст редактора для обычного диалога без базы знаний. */
    fun ideBlock(ide: IdeContext?, ru: Boolean): String {
        if (ide == null) return ""
        return buildString {
            append(if (ru) "Контекст из IDE: файл `" else "IDE context: file `").append(ide.displayPath).append('`')
            ide.symbol?.let { append(if (ru) ", символ " else ", symbol ").append(it) }
            ide.caretLine?.let { append(if (ru) ", строка " else ", line ").append(it) }
            appendLine()
            ide.selection?.takeIf { it.isNotBlank() }?.let {
                appendLine(if (ru) "Выделенный код:" else "Selected code:")
                append("```").appendLine(ide.language?.lowercase().orEmpty())
                appendLine(it.trimEnd())
                appendLine("```")
            }
            appendLine()
        }
    }

    fun rewriteSystem(): String =
        "Перепиши последний вопрос пользователя так, чтобы он был понятен без предыдущего диалога. " +
            "Сохрани язык вопроса, имена классов, сервисов и терминов. Верни только сам вопрос, без пояснений."

    fun refusal(question: String): String =
        if (isRussian(question)) "В базе знаний нет информации, чтобы ответить на этот вопрос. Загрузите документацию по теме или уточните вопрос."
        else "The knowledge base has no information to answer this question. Add documentation on the topic or rephrase the question."

    fun emptyBase(question: String): String =
        if (isRussian(question)) "База знаний этого проекта пока пуста: загрузите документы во вкладке «База знаний»."
        else "This project's knowledge base is empty: add documents on the Knowledge Base tab."
}
