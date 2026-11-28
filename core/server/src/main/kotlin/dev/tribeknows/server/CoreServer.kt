package dev.tribeknows.server

import dev.tribeknows.engine.Engine
import dev.tribeknows.llm.embed.EmbeddingProvider
import dev.tribeknows.protocol.EmbeddingSettings
import dev.tribeknows.engine.SecretStore
import dev.tribeknows.engine.TribePaths
import dev.tribeknows.llm.LangChain4jGateway
import dev.tribeknows.llm.LlmGateway
import dev.tribeknows.protocol.CoreDescriptor
import dev.tribeknows.protocol.TribeJson
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class AlreadyRunningException(message: String) : RuntimeException(message)

/**
 * Процесс ядра: блокировка единственного экземпляра, HTTP-сервер на 127.0.0.1,
 * файл-описатель для клиентов и завершение по простою.
 */
class CoreServer(
    private val paths: TribePaths,
    private val version: String,
    private val idleTimeout: Duration = 15.minutes,
    gateway: LlmGateway = LangChain4jGateway(),
    secrets: SecretStore = SecretStore(),
    embeddingFactory: ((EmbeddingSettings, String?) -> EmbeddingProvider)? = null,
) {
    private val log = LoggerFactory.getLogger(CoreServer::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stopped = AtomicBoolean(false)
    private val stopLatch = CountDownLatch(1)

    val activity = ActivityTracker()
    private val token = newToken()
    private val gateway = gateway
    private val secrets = secrets
    private val embeddingFactory = embeddingFactory
    private var engine: Engine? = null
    private lateinit var context: ApiContext

    private var lockChannel: FileChannel? = null
    private var lock: FileLock? = null
    private var server: EmbeddedServer<*, *>? = null

    var descriptor: CoreDescriptor? = null
        private set

    /** Запускает ядро. Если другой экземпляр уже держит блокировку — [AlreadyRunningException]. */
    fun start(): CoreDescriptor {
        paths.ensureDirs()
        acquireLock()
        try {
            // Ядро открывает реестр и индексы только после блокировки: писатель Lucene может быть один
            val core = Engine(paths, gateway, secrets, scope, embeddingFactory).also { engine = it }
            activity.externalBusy = { core.isBusy }
            context = ApiContext(version, token, core, activity) { scope.launch { delay(100); stop() } }
            val engine = embeddedServer(CIO, port = 0, host = LOOPBACK) {
                tribeModule(context)
                mcpModule(core, version)
            }
            engine.start(wait = false)
            server = engine
            val port = runBlocking { engine.engine.resolvedConnectors().first().port }

            val d = CoreDescriptor(
                pid = ProcessHandle.current().pid(),
                port = port,
                token = token,
                version = version,
                startedAt = System.currentTimeMillis(),
            )
            writeDescriptor(d)
            descriptor = d
            startIdleWatchdog()
            log.info("Ядро TribeKnows {} запущено: http://{}:{}, pid {}", version, LOOPBACK, port, d.pid)
            return d
        } catch (e: Throwable) {
            stop()
            throw e
        }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        log.info("Ядро останавливается")
        scope.cancel()
        runCatching { deleteOwnDescriptor() }
        runCatching { server?.stop(gracePeriodMillis = 200, timeoutMillis = 1500) }
        runCatching { engine?.close() }
        runCatching { lock?.release() }
        runCatching { lockChannel?.close() }
        stopLatch.countDown()
    }

    fun awaitStop() = stopLatch.await()

    val isStopped: Boolean get() = stopped.get()

    private fun acquireLock() {
        val channel = FileChannel.open(paths.lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        val acquired = try {
            channel.tryLock()
        } catch (_: OverlappingFileLockException) {
            null
        }
        if (acquired == null) {
            channel.close()
            throw AlreadyRunningException("Ядро TribeKnows уже запущено (блокировка ${paths.lockFile})")
        }
        lockChannel = channel
        lock = acquired
    }

    /** Файл содержит токен, поэтому права выставляются до переименования в итоговое имя. */
    private fun writeDescriptor(d: CoreDescriptor) {
        val tmp = paths.descriptorFile.resolveSibling("core.json.tmp")
        Files.deleteIfExists(tmp)
        Files.createFile(tmp)
        TribePaths.restrictToOwner(tmp)
        Files.writeString(tmp, TribeJson.encodeToString(CoreDescriptor.serializer(), d))
        Files.move(tmp, paths.descriptorFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun deleteOwnDescriptor() {
        val mine = descriptor ?: return
        val file = paths.descriptorFile
        if (!Files.isRegularFile(file)) return
        val onDisk = runCatching { TribeJson.decodeFromString(CoreDescriptor.serializer(), Files.readString(file)) }.getOrNull()
        if (onDisk == null || onDisk.token == mine.token) Files.deleteIfExists(file)
    }

    private fun startIdleWatchdog() {
        val period = minOf(idleTimeout / 4, 30.seconds).coerceAtLeast(Duration.parse("100ms"))
        scope.launch {
            while (isActive) {
                delay(period)
                if (activity.idleFor() >= idleTimeout) {
                    log.info("Нет клиентов и задач дольше {} — ядро завершается", idleTimeout)
                    // Отдельный поток: stop() отменяет эту корутину
                    Thread({ stop() }, "tribe-idle-stop").start()
                    return@launch
                }
            }
        }
    }

    companion object {
        const val LOOPBACK = "127.0.0.1"

        private fun newToken(): String {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
