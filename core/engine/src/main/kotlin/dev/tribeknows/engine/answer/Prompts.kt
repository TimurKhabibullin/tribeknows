package dev.tribeknows.engine.answer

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

    val GROUNDED_SYSTEM = """
        Ты TribeKnows — помощник разработчика. Отвечай только по пронумерованным фрагментам из базы знаний проекта.

        Правила:
        1. Каждое утверждение подкрепляй номером фрагмента в квадратных скобках сразу после утверждения: [1] или [2][3].
        2. Используй только номера фрагментов, которые тебе даны. Не придумывай номера и источники.
        3. Если во фрагментах нет ответа, прямо скажи, что в базе знаний этого нет, и не додумывай. Общие знания не выдавай за данные проекта.
        4. Отвечай на языке вопроса. Кратко и по делу; код оформляй блоками Markdown.
    """.trimIndent()

    fun groundedUser(question: String, hits: List<SearchHit>): String = buildString {
        appendLine("Фрагменты из базы знаний:")
        appendLine()
        hits.forEachIndexed { i, h ->
            append("[").append(i + 1).append("] ").append(h.link.label())
            h.link.serviceName?.let { append(" (сервис ").append(it).append(")") }
            appendLine()
            appendLine(h.text.trim())
            appendLine()
        }
        appendLine("Вопрос: $question")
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
