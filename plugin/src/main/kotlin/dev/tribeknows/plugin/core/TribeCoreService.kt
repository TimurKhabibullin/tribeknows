package dev.tribeknows.plugin.core

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.extensions.PluginId
import dev.tribeknows.plugin.settings.TribeSecrets
import dev.tribeknows.protocol.CoreState
import dev.tribeknows.protocol.SecretsRequest
import dev.tribeknows.protocol.TribeHome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

sealed interface CoreUiState {
    data object Stopped : CoreUiState
    data object Starting : CoreUiState
    data object Ready : CoreUiState
    data object Busy : CoreUiState
    data class Unavailable(val reason: String) : CoreUiState
}

/**
 * Связь IDE с ядром: запуск, проверка, перезапуск и сигнал присутствия.
 * Один экземпляр на приложение — ядро общее для всех открытых проектов.
 */
@Service(Service.Level.APP)
class TribeCoreService(val scope: CoroutineScope) {
    private val log = logger<TribeCoreService>()
    private val mutex = Mutex()
    private val heartbeatStarted = AtomicBoolean(false)

    @Volatile
    private var client: CoreClient? = null

    private val _state = MutableStateFlow<CoreUiState>(CoreUiState.Stopped)
    val state: StateFlow<CoreUiState> = _state

    /** Клиент к работающему ядру; при необходимости запускает его. Бросает [CoreStartException]. */
    suspend fun client(): CoreClient {
        client?.let { return it }
        return mutex.withLock {
            client ?: connect().also { client = it }
        }
    }

    /** Запуск в фоне без ожидания: для старта IDE и кнопки «запустить заново». */
    fun ensureStartedAsync() {
        scope.launch {
            try {
                client()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // состояние уже выставлено в connect()
            }
        }
    }

    /** Передаёт ядру актуальные ключи, например после изменения в настройках. */
    suspend fun pushSecrets() {
        val c = client()
        val keys = TribeSecrets.loadAll()
        runInterruptible(Dispatchers.IO) { c.putSecrets(SecretsRequest(keys)) }
    }

    private suspend fun connect(): CoreClient {
        _state.value = CoreUiState.Starting
        try {
            val connected = runInterruptible(Dispatchers.IO) { launcher().connect() }
            // Ядро держит ключи только в памяти: после каждого запуска передаём их заново
            val keys = TribeSecrets.loadAll()
            runInterruptible(Dispatchers.IO) { connected.putSecrets(SecretsRequest(keys)) }
            _state.value = CoreUiState.Ready
            startHeartbeat()
            return connected
        } catch (e: CancellationException) {
            _state.value = CoreUiState.Stopped
            throw e
        } catch (e: Exception) {
            log.warn("Не удалось запустить ядро TribeKnows", e)
            _state.value = CoreUiState.Unavailable(e.message ?: e.javaClass.simpleName)
            throw e
        }
    }

    private fun launcher(): CoreLauncher {
        val plugin = PluginManagerCore.getPlugin(PluginId.getId(PLUGIN_ID))
            ?: throw CoreStartException("Плагин $PLUGIN_ID не найден среди загруженных")
        return CoreLauncher(
            home = TribeHome.resolve(),
            javaExecutable = CoreLauncher.currentJava(),
            coreLibDir = plugin.pluginPath.resolve("core").resolve("lib"),
            expectedVersion = plugin.version,
            log = { log.info(it) },
        )
    }

    private fun startHeartbeat() {
        if (!heartbeatStarted.compareAndSet(false, true)) return
        scope.launch {
            while (isActive) {
                delay(HEARTBEAT_MS)
                val current = client
                if (current == null) {
                    // Ядро пропало — пробуем поднять заново, пока IDE открыта
                    runCatching { client() }.onFailure { if (it is CancellationException) throw it }
                    continue
                }
                try {
                    val health = runInterruptible(Dispatchers.IO) {
                        current.presence()
                        current.health()
                    }
                    _state.value = if (health.state == CoreState.BUSY) CoreUiState.Busy else CoreUiState.Ready
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.info("Ядро TribeKnows не отвечает: ${e.message}")
                    client = null
                    _state.value = CoreUiState.Unavailable(e.message ?: "нет ответа")
                }
            }
        }
    }

    /** Сообщает сервису, что запрос к ядру не удался: следующий вызов [client] переподключится. */
    fun reportFailure(failed: CoreClient, error: Throwable) {
        if (client === failed && error !is CoreApiException) {
            client = null
            _state.value = CoreUiState.Unavailable(error.message ?: "нет ответа")
        }
    }

    companion object {
        const val PLUGIN_ID = "dev.tribeknows"
        private const val HEARTBEAT_MS = 30_000L

        fun getInstance(): TribeCoreService = service()
    }
}
