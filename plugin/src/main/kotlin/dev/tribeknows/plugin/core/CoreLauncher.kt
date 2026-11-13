package dev.tribeknows.plugin.core

import dev.tribeknows.protocol.CoreDescriptor
import dev.tribeknows.protocol.TribeHome
import dev.tribeknows.protocol.TribeJson
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class CoreStartException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Находит работающее ядро или запускает новое. Не зависит от API IDE,
 * поэтому проверяется обычными тестами на настоящем процессе ядра.
 */
class CoreLauncher(
    private val home: Path,
    private val javaExecutable: Path,
    private val coreLibDir: Path,
    private val expectedVersion: String,
    private val startTimeout: Duration = Duration.ofSeconds(40),
    private val extraArgs: List<String> = emptyList(),
    private val log: (String) -> Unit = {},
) {
    private val descriptorFile: Path = TribeHome.descriptorFile(home)

    /** Возвращает клиента к ядру нужной версии; при необходимости запускает или перезапускает ядро. */
    @Synchronized
    fun connect(): CoreClient {
        findRunning()?.let { return it }
        return start()
    }

    /** Клиент к уже работающему ядру подходящей версии или `null`. Ядро другой версии просит завершиться. */
    fun findRunning(): CoreClient? {
        val descriptor = readDescriptor() ?: return null
        val client = CoreClient(descriptor)
        val health = try {
            client.health()
        } catch (e: IOException) {
            log("Описатель ядра есть, но ядро не отвечает (pid ${descriptor.pid}): ${e.message}")
            return null
        }
        if (health.version == expectedVersion) return client

        log("Работает ядро версии ${health.version}, нужна $expectedVersion — перезапуск")
        runCatching { client.shutdown() }
        waitUntil(Duration.ofSeconds(10)) { readDescriptor()?.token != descriptor.token }
        return null
    }

    private fun start(): CoreClient {
        if (!Files.isDirectory(coreLibDir)) throw CoreStartException("Не найден каталог ядра: $coreLibDir")
        val logDir = TribeHome.logDir(home)
        Files.createDirectories(logDir)
        val output = logDir.resolve("core-stdout.log").toFile()

        val command = buildList {
            add(javaExecutable.toString())
            add("-Xmx2g")
            add("-Dfile.encoding=UTF-8")
            add("-D${TribeHome.PROPERTY}=$home")
            add("-cp")
            add(coreLibDir.toString() + File.separator + "*")
            add(MAIN_CLASS)
            add("serve")
            addAll(extraArgs)
        }
        log("Запуск ядра: ${command.joinToString(" ")}")
        val process = try {
            ProcessBuilder(command)
                .directory(home.toFile().also { it.mkdirs() })
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(output))
                .start()
        } catch (e: IOException) {
            throw CoreStartException("Не удалось запустить ядро: ${e.message}", e)
        }
        // Ядро живёт дольше IDE и обслуживает несколько окон: stdin ему не нужен
        runCatching { process.outputStream.close() }

        var client: CoreClient? = null
        val ready = waitUntil(startTimeout) {
            // Код 3 — другой процесс успел запуститься раньше (например, вторая IDE): подключаемся к нему
            if (!process.isAlive && process.exitValue() != EXIT_ALREADY_RUNNING) return@waitUntil true
            client = readDescriptor()?.let { d ->
                CoreClient(d).takeIf { c -> runCatching { c.health().version == expectedVersion }.getOrDefault(false) }
            }
            client != null
        }
        client?.let { return it }
        if (!ready) {
            process.destroy()
            throw CoreStartException("Ядро не запустилось за ${startTimeout.seconds} с. Журнал: $output")
        }
        throw CoreStartException("Ядро завершилось с кодом ${process.exitValue()}. Журнал: $output")
    }

    private fun readDescriptor(): CoreDescriptor? = try {
        if (Files.isRegularFile(descriptorFile)) {
            TribeJson.decodeFromString(CoreDescriptor.serializer(), Files.readString(descriptorFile))
        } else null
    } catch (_: Exception) {
        null // файл в процессе записи или повреждён
    }

    private inline fun waitUntil(timeout: Duration, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(100)
        }
        return condition()
    }

    companion object {
        const val MAIN_CLASS = "dev.tribeknows.server.MainKt"
        const val EXIT_ALREADY_RUNNING = 3

        /** Исполняемый файл Java той среды, на которой работает текущий процесс (в IDE — её собственная). */
        fun currentJava(): Path {
            val bin = Path.of(System.getProperty("java.home"), "bin")
            val exe = if (System.getProperty("os.name").lowercase().contains("win")) "java.exe" else "java"
            return bin.resolve(exe)
        }
    }
}
