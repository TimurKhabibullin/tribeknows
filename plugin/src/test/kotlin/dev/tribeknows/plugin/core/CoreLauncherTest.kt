package dev.tribeknows.plugin.core

import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.ProviderTestRequest
import dev.tribeknows.protocol.Settings
import dev.tribeknows.protocol.TribeHome
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Сквозная проверка: плагин запускает настоящий процесс ядра из тех же JAR-файлов, что попадают в поставку. */
class CoreLauncherTest {
    private val home = Files.createTempDirectory("tribe-launcher-test")
    private val coreLib = Path.of(System.getProperty("tribe.test.coreLib"))
    private val version = System.getProperty("tribe.test.version")
    private val clients = mutableListOf<CoreClient>()

    private fun launcher(expected: String = version, lib: Path = coreLib) = CoreLauncher(
        home = home,
        javaExecutable = CoreLauncher.currentJava(),
        coreLibDir = lib,
        expectedVersion = expected,
        extraArgs = listOf("--idle-seconds", "60"),
    )

    private fun connect(l: CoreLauncher = launcher()): CoreClient = l.connect().also { clients += it }

    @AfterTest
    fun stopCores() {
        clients.forEach { runCatching { it.shutdown() } }
        val deadline = System.currentTimeMillis() + 5000
        while (Files.exists(TribeHome.descriptorFile(home)) && System.currentTimeMillis() < deadline) Thread.sleep(50)
    }

    @Test
    fun `starts the core and reuses it on the next connect`() {
        val first = connect()
        assertEquals(version, first.health().version)
        assertTrue(ProcessHandle.of(first.descriptor.pid).isPresent)
        assertNotEquals(ProcessHandle.current().pid(), first.descriptor.pid, "ядро — отдельный процесс")

        val second = connect()
        assertEquals(first.descriptor, second.descriptor)
    }

    @Test
    fun `settings and chat work through the real process`() {
        val client = connect()
        // Адрес, на котором никто не слушает: проверяем путь ошибки без обращения в сеть
        val model = ModelSettings(ProviderKind.OPENAI_COMPATIBLE, "none", "http://127.0.0.1:9/v1")
        client.putSettings(Settings(chat = model))
        assertEquals(model, client.getSettings().chat)

        val events = mutableListOf<ChatEvent>()
        client.chat(ChatRequest(listOf(ChatMessage(ChatRole.USER, "привет")))) { events += it }
        // Сначала номер диалога в истории, затем ошибка подключения к модели
        assertIs<ChatEvent.Started>(events.first())
        assertIs<ChatEvent.Error>(events.last())

        assertFalse(client.testProvider(ProviderTestRequest(model)).ok)
    }

    @Test
    fun `core of another version is replaced`() {
        val old = connect()
        val replaced = assertFailsWith<CoreStartException> {
            // Ядра «версии 9.9.9» не существует: старое должно быть остановлено, новое — не пройти проверку версии
            CoreLauncher(home, CoreLauncher.currentJava(), coreLib, "9.9.9", Duration.ofSeconds(8)).connect()
        }
        assertTrue(replaced.message!!.isNotBlank())
        assertFalse(ProcessHandle.of(old.descriptor.pid).map { it.isAlive }.orElse(false) &&
            runCatching { old.health() }.isSuccess, "старое ядро должно было завершиться")
    }

    @Test
    fun `stale descriptor is ignored`() {
        val file = TribeHome.descriptorFile(home)
        Files.createDirectories(file.parent)
        Files.writeString(file, """{"pid":1,"port":9,"token":"x","version":"$version","startedAt":0}""")
        assertEquals(version, connect().health().version)
    }

    @Test
    fun `missing core directory gives a clear error`() {
        val e = assertFailsWith<CoreStartException> { launcher(lib = home.resolve("nope")).connect() }
        assertTrue("nope" in e.message!!)
    }
}
