package dev.tribeknows.engine.agent

import dev.tribeknows.engine.EngineFixture
import dev.tribeknows.llm.LlmToolCall
import dev.tribeknows.protocol.FileAction
import dev.tribeknows.protocol.ServiceKind
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentToolsTest {
    private val f = EngineFixture(autoIndexCode = false)
    private val e get() = f.engine
    private val root = Files.createTempDirectory("tribe-tools").toRealPath()
    private val project = e.registry.createProject("P")

    init {
        write("src/main/java/a/Owner.java", "package a;\n\npublic class Owner {\n    void save() {\n        repo.save(this);\n    }\n\n    void delete() {\n        repo.delete(this);\n    }\n}\n")
        write("src/main/resources/application.yml", "server:\n  port: 8080\n")
        write("README.md", "# Owners\n")
        write(".gitignore", "local/\n")
        write("local/notes.txt", "private")
        write("build/classes/a/Owner.class", "binary")
        write(".tribe/testing.md", "---\ngenerated: true\n---\n# Тестирование\nJUnit 5 и Mockito.\n")
    }

    private val service = e.registry.createService(project.id, "owners", root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
    private val ws = Workspace(service, listOf(service))
    private val tools = AgentTools(ws, e.search, { emptyList() }, { emptySet() })

    @AfterTest
    fun close() = f.close()

    private fun write(rel: String, text: String) {
        val p: Path = root.resolve(rel)
        Files.createDirectories(p.parent)
        Files.writeString(p, text)
    }

    private fun run(name: String, args: String) = tools.run(LlmToolCall("1", name, args))

    @Test
    fun `find, grep and symbols see the service but not ignored or build files`() {
        assertEquals("src/main/java/a/Owner.java", run("find_files", """{"pattern":"**/Owner.java"}""").text)
        assertEquals("README.md", run("find_files", """{"pattern":"*.md"}""").text, "шаблон без / сравнивается с именем; заметки не в списке")
        val grep = run("grep", """{"text":"REPO."}""").text
        assertEquals(listOf("src/main/java/a/Owner.java:5: repo.save(this);", "src/main/java/a/Owner.java:9: repo.delete(this);"), grep.lines())
        assertTrue(run("grep", """{"text":"repo\\.(save|delete)","regex":true,"path_pattern":"**/*.java"}""").text.lines().size == 2)
        assertFalse(run("grep", """{"text":"private"}""").text.contains("local/"), "исключённое .gitignore не ищется")
        assertFalse(run("read_file", """{"path":"local/notes.txt"}""").ok)
        assertFalse(run("read_file", """{"path":"build/classes/a/Owner.class"}""").ok)

        val type = run("find_symbol", """{"name":"Owner"}""").text
        assertTrue(type.startsWith("src/main/java/a/Owner.java:3-11  public class Owner\n  · void save()"), type)
        assertEquals("src/main/java/a/Owner.java:8  Owner: void delete()", run("find_symbol", """{"name":"Owner.delete"}""").text, "метод по Class.method")
        assertTrue("JUnit 5" in run("get_note", """{"name":"testing"}""").text)
        assertFalse(run("get_note", """{"name":"secrets"}""").ok)
        assertTrue(run("read_file", """{"path":".tribe/testing.md"}""").ok, "заметки читать можно")
        assertTrue(run("list_services", "{}").text.contains("owners — этот сервис"))
    }

    @Test
    fun `read_file pages long files and numbers lines`() {
        write("Long.java", (1..600).joinToString("\n") { "// line $it" })
        val first = run("read_file", """{"path":"Long.java"}""").text
        assertTrue(first.startsWith("Long.java: 600 строк, показаны 1–250"), first.lineSequence().first())
        val tail = run("read_file", """{"path":"Long.java","from_line":"590"}""").text
        assertTrue(tail.lines().last() == "600\t// line 600", tail.lines().last())
    }

    @Test
    fun `edit needs a unique fragment and forgives lost indentation`() {
        val path = "src/main/java/a/Owner.java"
        val blind = run("edit_file", """{"path":"$path","old_text":"(this);","new_text":"(owner);"}""")
        assertFalse(blind.ok)
        assertTrue("Сначала прочитайте" in blind.text, "правка вслепую не применяется")
        run("read_file", """{"path":"$path"}""")
        val twice = run("edit_file", """{"path":"$path","old_text":"(this);","new_text":"(owner);"}""")
        assertFalse(twice.ok)
        assertTrue("2 раз" in twice.text)
        assertTrue(run("edit_file", """{"path":"$path","old_text":"(this);","new_text":"(owner);","replace_all":true}""").ok)

        // Модель потеряла отступы: строки совпадают без пробелов по краям
        val loose = run("edit_file", """{"path":"$path","old_text":"void save() {\nrepo.save(owner);\n}","new_text":"void save() {\nrepo.saveAndFlush(owner);\n}"}""")
        assertTrue(loose.ok, loose.text)
        val text = ws.read(root.resolve(path))!!
        assertTrue("    void save() {\n    repo.saveAndFlush(owner);\n    }" in text, text)
        val missing = run("edit_file", """{"path":"$path","old_text":"    void remove() {\n        repo.delete(owner);","new_text":"x"}""")
        assertFalse(missing.ok)
        assertTrue("Похожие места" in missing.text && "9\t        repo.delete(owner);" in missing.text, missing.text)
        assertFalse(run("edit_file", """{"path":"New.java","old_text":"a","new_text":"b"}""").ok, "новый файл — через write_file")
        assertTrue(Files.readString(root.resolve(path)).contains("repo.save(this);"), "диск не тронут")
    }

    @Test
    fun `change set has create and delete, and an edit undone by the agent disappears`() {
        run("write_file", """{"path":"src/main/java/a/Pet.java","content":"package a;\npublic class Pet { }\n"}""")
        run("delete_file", """{"path":"README.md"}""")
        val original = Files.readString(root.resolve("src/main/resources/application.yml"))
        run("write_file", """{"path":"src/main/resources/application.yml","content":"server:\n  port: 9090\n"}""")
        // Возврат к исходному тексту — файла в наборе больше нет
        run("write_file", """{"path":"src/main/resources/application.yml","content":${kotlinx.serialization.json.JsonPrimitive(original)}}""")

        assertEquals(listOf("src/main/java/a/Owner.java", "src/main/java/a/Pet.java", "src/main/resources/application.yml"), run("find_files", """{"pattern":"**"}""").text.lines())
        assertFalse(run("read_file", """{"path":"README.md"}""").ok, "удалённый файл больше не читается")

        val set = ws.changes("id", "t", null, tools::problems)
        assertEquals(mapOf("src/main/java/a/Pet.java" to FileAction.CREATE, "README.md" to FileAction.DELETE), set.files.associate { it.path to it.action })
        assertFalse(run("delete_file", """{"path":"README.md"}""").ok, "удалять уже нечего")
    }

    @Test
    fun `case, dangling links, encodings and slow patterns do not get past the sandbox`() {
        write(".env", "PASSWORD=secret")
        write(".git/config", "[core]\n")
        // Имена с другим регистром на нечувствительной к нему ФС — те же файлы
        if (Files.exists(root.resolve(".ENV"))) {
            assertFalse(run("read_file", """{"path":".ENV"}""").ok, ".ENV — это .env")
            assertFalse(run("read_file", """{"path":".GIT/config"}""").ok, ".GIT — это .git")
            assertFalse(run("write_file", """{"path":".GIT/config","content":"x"}""").ok)
        }
        assertFalse(run("read_file", """{"path":".git/config"}""").ok)

        // Висячая ссылка наружу: запись по ней ушла бы за корень
        Files.createSymbolicLink(root.resolve("src/main/java/a/Link.java"), Path.of("/tmp/tribe-nonexistent-target-${System.nanoTime()}.java"))
        assertFalse(run("write_file", """{"path":"src/main/java/a/Link.java","content":"x"}""").ok)

        Files.write(root.resolve("src/main/java/a/Cp1251.java"), "// Привет\nclass Cp1251 {}\n".toByteArray(charset("windows-1251")))
        val legacy = run("read_file", """{"path":"src/main/java/a/Cp1251.java"}""")
        assertFalse(legacy.ok)
        assertTrue("UTF-8" in legacy.text, legacy.text)

        // Java гасит классический (a+)+$, а этот шаблон перебирает минуты
        write("Slow.txt", "a".repeat(60) + "!")
        val started = System.nanoTime()
        val slow = run("grep", """{"text":"(.*a){14}$","regex":true}""")
        assertTrue((System.nanoTime() - started) / 1e9 < 10, "поиск прерван по времени")
        assertFalse(slow.ok)
    }

    @Test
    fun `loose edits delete lines cleanly and keep nested indentation`() {
        val path = "src/main/java/a/Owner.java"
        run("read_file", """{"path":"$path"}""")
        assertTrue(run("edit_file", """{"path":"$path","old_text":"void delete() {\nrepo.delete(this);\n}","new_text":""}""").ok)
        assertTrue(run("edit_file", """{"path":"$path","old_text":"void save() {\nrepo.save(this);\n}","new_text":"void save() {\n    if (ok) {\n        repo.save(this);\n    }\n}"}""").ok)
        val text = ws.read(root.resolve(path))!!
        assertTrue("    void save() {\n        if (ok) {\n            repo.save(this);\n        }\n    }" in text, text)
        assertFalse("delete" in text, text)
        assertFalse("    }\n\n\n" in text, "на месте удалённого блока нет лишней пустой строки: $text")
    }

    @Test
    fun `bad arguments and unknown tools come back as errors`() {
        assertFalse(run("read_file", "not json").ok)
        assertFalse(run("read_file", "{}").ok)
        assertTrue(run("drop_database", "{}").text.contains("Инструмента drop_database нет"))
        assertEquals("read_file src/A.java (vets)", tools.summary(LlmToolCall("1", "read_file", """{"path":"src/A.java","service":"vets"}""")))
    }
}
