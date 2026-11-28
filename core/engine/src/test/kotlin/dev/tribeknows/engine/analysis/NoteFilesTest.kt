package dev.tribeknows.engine.analysis

import dev.tribeknows.protocol.NoteStatus
import java.nio.file.Files
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NoteFilesTest {
    private val files = listOf(
        "src/main/java/com/example/orders/service/OrderService.java",
        "src/main/java/com/example/orders/api/OrderController.java",
        "src/main/resources/application.yml",
        "build.gradle.kts",
    )

    @Test
    fun `references are checked, completed and turned into links`() {
        val text = """
            # Принятые подходы
            ## Транзакции
            - Транзакции объявляются на методах сервиса (`src/main/java/com/example/orders/service/OrderService.java`).
            - Контроллеры тонкие, см. `OrderController.java`.
            - Ошибки отдаются как ProblemDetail (`src/main/java/com/example/orders/error/ProblemHandler.java`).
            - Сервис в другом каталоге: `src/main/java/com/example/orders/core/OrderService.java`, `src/main/java/com/example/Ghost.java`.
            - Контроллер (src/main/java/com/example/orders/api/OrderController) без расширения.
            - Настройки сервера (src/main/resources/application.yml) в скобках.
            - Настройки в [application.yml](src/main/resources/application.yml) и `src/main/java/Missing.java`.
            - Сервис использует `OrderService` и Lombok.
            ```java
            // `src/main/java/Fake.java` в блоке кода не проверяется
            ```
        """.trimIndent()
        val r = RefChecker(files).check(text)
        assertEquals(1, r.removedLines, "утверждение только с выдуманной ссылкой удаляется")
        assertFalse(r.text.contains("ProblemHandler"))
        assertTrue(r.text.contains("[`OrderService.java`](../src/main/java/com/example/orders/service/OrderService.java)"), r.text)
        assertTrue(r.text.contains("[`OrderController.java`](../src/main/java/com/example/orders/api/OrderController.java)"), "полный путь достраивается по имени файла")
        assertTrue(r.text.contains("[application.yml](../src/main/resources/application.yml)"))
        assertFalse(r.text.contains("Missing.java"), "выдуманная ссылка в строке с настоящей убирается")
        assertTrue(r.text.contains("Настройки в [application.yml](../src/main/resources/application.yml).\n"), r.text)
        assertTrue(r.text.contains("Сервис использует `OrderService` и Lombok."), "имя класса без расширения — не ссылка")
        assertTrue(r.text.contains("`src/main/java/Fake.java` в блоке кода"))
        assertTrue(r.text.contains("- Сервис в другом каталоге: [`OrderService.java`](../src/main/java/com/example/orders/service/OrderService.java).\n"), "неверный каталог исправлен, висящая запятая убрана: " + r.text)
        assertTrue(r.text.contains("Контроллер [`OrderController.java`](../src/main/java/com/example/orders/api/OrderController.java) без расширения."), r.text)
        assertTrue(r.text.contains("Настройки сервера ([`application.yml`](../src/main/resources/application.yml)) в скобках."), r.text)
        assertEquals(6, r.validRefs)
        assertEquals(3, r.invalidRefs)
    }

    @Test
    fun `generated note is protected once edited by hand`() {
        val root = Files.createTempDirectory("tribe-notes")
        val first = NoteFiles.compose("# Архитектура\n\nСлои: api, service.\n", "ollama:gemma3:4b")
        assertFalse(NoteFiles.write(root, "architecture", first).proposed)
        val note = NoteFiles.notePath(root, "architecture")
        assertEquals(NoteStatus.GENERATED, NoteFiles.status(note.readText()))
        assertEquals("ollama:gemma3:4b", NoteFiles.info(root, "architecture")!!.model)

        // Повторный анализ без ручных правок просто перезаписывает
        assertFalse(NoteFiles.write(root, "architecture", NoteFiles.compose("# Архитектура\n\nВторая версия.\n", "m")).proposed)

        // Ручная правка: новая версия уходит в .proposed
        note.writeText(note.readText() + "\nДобавлено вручную.\n")
        assertEquals(NoteStatus.EDITED, NoteFiles.status(note.readText()))
        val w = NoteFiles.write(root, "architecture", NoteFiles.compose("# Архитектура\n\nТретья версия.\n", "m"))
        assertTrue(w.proposed)
        assertTrue(note.readText().contains("Добавлено вручную."), "ручная правка на месте")
        assertNotNull(NoteFiles.info(root, "architecture")!!.proposedPath)

        NoteFiles.accept(root, "architecture")
        assertTrue(note.readText().contains("Третья версия."))
        assertEquals(NoteStatus.GENERATED, NoteFiles.status(note.readText()))

        // Файл без заголовка — заметка пользователя, тоже не перезаписывается
        val custom = NoteFiles.notePath(root, "testing")
        custom.writeText("# Мои правила тестов\n")
        assertEquals(NoteStatus.CUSTOM, NoteFiles.status(custom.readText()))
        assertTrue(NoteFiles.write(root, "testing", NoteFiles.compose("# Тестирование\n", "m")).proposed)
        assertTrue(NoteFiles.reject(root, "testing"))
        assertEquals("# Мои правила тестов\n", custom.readText())
    }
}
