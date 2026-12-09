package dev.tribeknows.engine.agent

/**
 * Тексты для агента. Инструкция — на языке просьбы: маленькие модели отвечают на языке инструкции.
 * Имена инструментов — из [AgentTools].
 */
internal object AgentPrompts {

    fun system(service: String, others: List<String>, links: List<String>, notes: List<Pair<String, String>>, files: String, ide: String, ru: Boolean): String = buildString {
        if (ru) {
            append("Ты TribeKnows — агент, который меняет код в IntelliJ IDEA по просьбе разработчика. ")
            append("Ты работаешь в сервисе «$service»: менять можно только его файлы, пути — от корня сервиса.")
            if (others.isNotEmpty()) append(" Другие сервисы проекта можно читать, указав параметр service: ${others.joinToString()}.")
            if (links.isNotEmpty()) append(" Сервис связан с: ${links.joinToString()}.")
            append("\n\nКак работать:\n")
            append("1. Сначала разберись в коде: найди нужные файлы (${AgentTools.FIND}, ${AgentTools.GREP}, ${AgentTools.SYMBOL}, ${AgentTools.SEARCH}) и прочитай их (${AgentTools.READ}). Не выдумывай классы, методы и пути — бери их из списка файлов ниже и из результатов инструментов. Не нашёл с первого раза — ищи иначе, а не сдавайся.\n")
            append("2. Делай так, как уже принято в сервисе: те же слои, библиотеки, стиль и именование, что в соседнем коде и в заметках ниже.\n")
            append("3. Меняй файлы инструментами ${AgentTools.EDIT} (точечно) и ${AgentTools.WRITE} (новый файл или полная замена). Изменения не пишутся на диск: разработчик увидит их и применит сам.\n")
            append("4. После каждой правки читай результат предварительной проверки и исправляй найденные проблемы.\n")
            append("5. Делай только то, о чём просили. Если просьба неясна или невыполнима — скажи об этом и не меняй файлы.\n")
            append("6. Закончив, кратко напиши, что изменено и почему. Без вызова инструментов твой ответ считается окончательным.\n")
        } else {
            append("You are TribeKnows, an agent that changes code in IntelliJ IDEA at the developer's request. ")
            append("You work in the service \"$service\": you may change only its files; paths are from the service root.")
            if (others.isNotEmpty()) append(" Other services of the project can be read with the service parameter: ${others.joinToString()}.")
            if (links.isNotEmpty()) append(" The service is linked with: ${links.joinToString()}.")
            append("\n\nHow to work:\n")
            append("1. Understand the code first: find the files (${AgentTools.FIND}, ${AgentTools.GREP}, ${AgentTools.SYMBOL}, ${AgentTools.SEARCH}) and read them (${AgentTools.READ}). Do not invent classes, methods or paths — take them from the file list below and from tool results. If the first search finds nothing, search differently instead of giving up.\n")
            append("2. Follow what the service already does: the same layers, libraries, style and naming as the neighbouring code and the notes below.\n")
            append("3. Change files with ${AgentTools.EDIT} (targeted) and ${AgentTools.WRITE} (a new file or a full rewrite). Changes are not written to disk: the developer reviews and applies them.\n")
            append("4. After every change read the preliminary check and fix the problems it reports.\n")
            append("5. Do only what was asked. If the request is unclear or impossible, say so and change nothing.\n")
            append("6. When done, briefly say what changed and why. An answer without tool calls is final.\n")
        }
        if (files.isNotBlank()) append(if (ru) "\n## Файлы кода сервиса\n" else "\n## Code files of the service\n").append(files).append('\n')
        for ((path, body) in notes) append("\n## ").append(path).append('\n').append(body).append('\n')
        if (ide.isNotBlank()) append('\n').append(ide)
    }

    fun previousChanges(files: List<String>, ru: Boolean): String =
        (if (ru) "Предыдущие изменения этого диалога ещё в силе и видны инструментам: " else "The previous changes of this conversation are still in place and visible to the tools: ") +
            files.joinToString()

    fun changesSummary(files: List<String>, ru: Boolean): String =
        (if (ru) "Набор изменений: " else "Change set: ") + files.joinToString()

    fun staleChanges(paths: List<String>, ru: Boolean) =
        if (ru) "Эти файлы изменились на диске после прошлого набора, и их прошлые правки не перенесены: ${paths.joinToString()}. Прочитайте их заново."
        else "These files changed on disk after the previous change set, and their previous edits were not carried over: ${paths.joinToString()}. Read them again."

    fun applyWithTools(ru: Boolean) =
        if (ru) "Файлы пока не изменены. Внеси изменения инструментами ${AgentTools.EDIT} или ${AgentTools.WRITE}: если инструмент вернул ошибку, исправь вызов по её тексту. Затем кратко опиши, что сделано. Если менять ничего не нужно — так и скажи."
        else "No files have been changed yet. Make the changes with ${AgentTools.EDIT} or ${AgentTools.WRITE}; if a tool returned an error, fix the call as it says. Then briefly say what was done. If nothing needs changing, say so."

    fun repeated(ru: Boolean) =
        if (ru) "Ошибка: этот вызов с теми же аргументами уже был несколько раз подряд. Используй полученный результат или закончи работу."
        else "Error: this exact call was already made several times in a row. Use the result you have or finish."

    fun loopStop(ru: Boolean) = if (ru) "Агент остановлен: он повторял один и тот же вызов." else "The agent was stopped: it kept repeating the same call."
    fun tokenStop(limit: Int, ru: Boolean) = if (ru) "Агент остановлен: израсходован лимит в $limit токенов на просьбу." else "The agent was stopped: the limit of $limit tokens per request was used up."
    fun stepStop(limit: Int, ru: Boolean) = if (ru) "Агент остановлен: сделано $limit шагов — это лимит на одну просьбу." else "The agent was stopped after $limit steps, the limit per request."
}
