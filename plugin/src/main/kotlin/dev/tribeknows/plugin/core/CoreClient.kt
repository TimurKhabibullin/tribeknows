package dev.tribeknows.plugin.core

import dev.tribeknows.protocol.ApiPaths
import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.CoreDescriptor
import dev.tribeknows.protocol.ErrorResponse
import dev.tribeknows.protocol.HealthResponse
import dev.tribeknows.protocol.ProviderTestRequest
import dev.tribeknows.protocol.ProviderTestResponse
import dev.tribeknows.protocol.SecretsRequest
import dev.tribeknows.protocol.Settings
import dev.tribeknows.protocol.TribeJson
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

class CoreApiException(val status: Int, message: String) : IOException(message)

/**
 * Клиент внутреннего API ядра на `java.net.http`: без Ktor и без собственных корутин,
 * которые плагину IDEA подключать нельзя. Все методы блокирующие — вызывать вне EDT.
 */
class CoreClient(val descriptor: CoreDescriptor) {
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .version(HttpClient.Version.HTTP_1_1)
        .build()

    fun health(timeout: Duration = Duration.ofSeconds(3)): HealthResponse =
        TribeJson.decodeFromString(HealthResponse.serializer(), send(get(ApiPaths.HEALTH, timeout)))

    fun presence() {
        send(post(ApiPaths.PRESENCE, null, Duration.ofSeconds(3)))
    }

    fun shutdown() {
        send(post(ApiPaths.SHUTDOWN, null, Duration.ofSeconds(3)))
    }

    fun getSettings(): Settings =
        TribeJson.decodeFromString(Settings.serializer(), send(get(ApiPaths.SETTINGS, DEFAULT_TIMEOUT)))

    fun putSettings(settings: Settings) {
        val body = TribeJson.encodeToString(Settings.serializer(), settings)
        send(request(ApiPaths.SETTINGS, DEFAULT_TIMEOUT).PUT(HttpRequest.BodyPublishers.ofString(body)))
    }

    fun putSecrets(secrets: SecretsRequest) {
        send(post(ApiPaths.SECRETS, TribeJson.encodeToString(SecretsRequest.serializer(), secrets), DEFAULT_TIMEOUT))
    }

    fun testProvider(request: ProviderTestRequest): ProviderTestResponse {
        val body = TribeJson.encodeToString(ProviderTestRequest.serializer(), request)
        return TribeJson.decodeFromString(
            ProviderTestResponse.serializer(),
            send(post(ApiPaths.PROVIDERS_TEST, body, Duration.ofSeconds(45))),
        )
    }

    /**
     * Потоковый ответ. Блокирует поток до конца ответа; прерывание потока обрывает соединение,
     * и ядро отменяет запрос к модели.
     */
    fun chat(request: ChatRequest, onEvent: (ChatEvent) -> Unit) {
        val body = TribeJson.encodeToString(ChatRequest.serializer(), request)
        val httpRequest = request(ApiPaths.CHAT, null)
            .header("Accept", "text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream())
        response.body().use { stream ->
            if (response.statusCode() !in 200..299) {
                throw CoreApiException(response.statusCode(), errorMessage(response.statusCode(), stream.readBytes().decodeToString()))
            }
            SseParser.parse(stream.bufferedReader()) { data ->
                onEvent(TribeJson.decodeFromString(ChatEvent.serializer(), data))
            }
        }
    }

    private fun request(path: String, timeout: Duration?): HttpRequest.Builder =
        HttpRequest.newBuilder(URI("http://127.0.0.1:${descriptor.port}$path"))
            .header("Authorization", "Bearer ${descriptor.token}")
            .header("Content-Type", "application/json")
            .apply { if (timeout != null) timeout(timeout) }

    private fun get(path: String, timeout: Duration) = request(path, timeout).GET()

    private fun post(path: String, body: String?, timeout: Duration) = request(path, timeout)
        .POST(if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))

    private fun send(builder: HttpRequest.Builder): String {
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() !in 200..299) {
            throw CoreApiException(response.statusCode(), errorMessage(response.statusCode(), response.body()))
        }
        return response.body()
    }

    private fun errorMessage(status: Int, body: String): String =
        runCatching { TribeJson.decodeFromString(ErrorResponse.serializer(), body).error }.getOrNull()
            ?: "HTTP $status"

    companion object {
        private val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(10)
    }
}
