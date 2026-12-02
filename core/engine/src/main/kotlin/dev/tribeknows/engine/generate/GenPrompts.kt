package dev.tribeknows.engine.generate

import dev.tribeknows.protocol.FileAction
import dev.tribeknows.protocol.PlannedFile

/** Запросы генерации. Код — строго в стиле сервиса; ответ — один файл целиком в блоке кода. */
object GenPrompts {
    val SYSTEM = """
        Ты — разработчик этого сервиса и пишешь код так, чтобы его нельзя было отличить от существующего.
        Правила:
        - Повторяй стиль образцов и гайдлайнов: те же библиотеки, аннотации, именование, структуру класса, обработку ошибок, способ внедрения зависимостей, вид тестов и моков.
        - Используй только классы и методы, которые есть в материалах или в стандартных библиотеках проекта. Не выдумывай методы у существующих классов: смотри их сигнатуры в материалах.
        - Пакет и импорты — как в соседних файлах. Комментарии — на том языке, на котором они написаны в образцах.
        - Ответ — только содержимое одного файла целиком в одном блоке кода, без пояснений до и после.
    """.trimIndent()

    val PLAN_SYSTEM = """
        Ты планируешь изменения в коде сервиса. Ответ — только JSON-массив без пояснений, например:
        [{"path": "src/main/java/com/example/orders/OrderService.java", "action": "modify", "purpose": "добавить метод отмены"}]
        path — путь от корня сервиса, action — create или modify. Изменяй существующие файлы только если без этого нельзя. Не больше 8 файлов.
    """.trimIndent()

    fun task(kind: String): String = kind

    fun file(task: String, plan: List<PlannedFile>, file: PlannedFile, current: String?, material: String, lang: String): String = buildString {
        appendLine("## Задача")
        appendLine(task)
        appendLine()
        if (plan.size > 1) {
            appendLine("## План изменений")
            plan.forEach { appendLine("- `${it.path}` (${if (it.action == FileAction.CREATE) "новый" else "изменить"}): ${it.purpose}") }
            appendLine()
        }
        append(material)
        if (current != null) {
            appendLine("## Текущее содержимое `${file.path}`")
            appendLine("```$lang")
            appendLine(current.trimEnd())
            appendLine("```")
            appendLine()
        }
        appendLine("## Что сделать")
        append(if (file.action == FileAction.CREATE) "Напиши новый файл `${file.path}` целиком: ${file.purpose}."
        else "Измени файл `${file.path}`: ${file.purpose}. Верни файл целиком, сохранив всё, что менять не нужно.")
        append(" Ответ — один блок ```$lang с полным содержимым файла.")
    }

    fun plan(instruction: String, material: String): String = buildString {
        appendLine("## Запрос")
        appendLine(instruction)
        appendLine()
        append(material)
        append("Составь план: какие файлы создать или изменить. Ответ — только JSON-массив.")
    }

    fun fix(path: String, content: String, problems: List<String>, lang: String, material: String, api: String = ""): String = buildString {
        appendLine("## Задача")
        appendLine("В сгенерированном файле `$path` найдены проблемы. Исправь их, остальное не меняй.")
        appendLine()
        appendLine("## Проблемы")
        problems.forEach { appendLine("- $it") }
        appendLine()
        if (api.isNotBlank()) {
            appendLine("## Настоящий API классов из проблем")
            appendLine("Других конструкторов и методов у этих классов нет. Используй только перечисленные; если нужного нет — " +
                "создай объект доступным конструктором и заполни сеттерами, а проверку того, чего класс не умеет, убери.")
            appendLine(api.trimEnd())
            appendLine()
        }
        append(material)
        appendLine("## Файл `$path`")
        appendLine("```$lang")
        appendLine(content.trimEnd())
        appendLine("```")
        appendLine()
        append("Верни исправленный файл целиком одним блоком ```$lang.")
    }

    /** Первый блок кода ответа; без блока — весь ответ. */
    fun extractCode(answer: String): String {
        val m = Regex("```[\\w+-]*\\s*\\n([\\s\\S]*?)\\n```").find(answer)
        val code = m?.groupValues?.get(1) ?: answer.trim().removePrefix("```").removeSuffix("```")
        return code.trimEnd() + "\n"
    }
}
