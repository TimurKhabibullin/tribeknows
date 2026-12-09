package dev.tribeknows.server

import dev.tribeknows.engine.ChatService
import dev.tribeknows.engine.Engine
import dev.tribeknows.engine.registry.RegistryException
import dev.tribeknows.engine.SecretStore
import dev.tribeknows.engine.SettingsStore
import dev.tribeknows.protocol.ApiPaths
import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.CoreState
import dev.tribeknows.protocol.ErrorResponse
import dev.tribeknows.protocol.HealthResponse
import dev.tribeknows.protocol.ProviderTestRequest
import dev.tribeknows.protocol.SecretsRequest
import dev.tribeknows.protocol.Settings
import dev.tribeknows.protocol.TribeJson
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeStringUtf8
import org.slf4j.LoggerFactory
import java.security.MessageDigest

class ApiContext(
    val version: String,
    val token: String,
    val engine: Engine,
    val activity: ActivityTracker,
    val requestShutdown: () -> Unit,
) {
    val settings: SettingsStore get() = engine.settings
    val secrets: SecretStore get() = engine.secrets
    val chat: ChatService get() = engine.chat

    val startedAtNanos: Long = System.nanoTime()
}

private val log = LoggerFactory.getLogger("dev.tribeknows.server.Api")

/** Все запросы обязаны нести токен из `core.json`: порт на 127.0.0.1 виден любому локальному процессу. */
private fun bearerAuth(token: String, activity: ActivityTracker) = createApplicationPlugin("TribeAuth") {
    val expected = token.toByteArray()
    onCall { call ->
        val presented = call.request.header(HttpHeaders.Authorization)?.removePrefix("Bearer ")?.trim().orEmpty()
        if (!MessageDigest.isEqual(expected, presented.toByteArray())) {
            call.respond(HttpStatusCode.Unauthorized, ErrorResponse("Неверный или отсутствующий токен"))
        } else {
            activity.touch()
        }
    }
}

fun Application.tribeModule(ctx: ApiContext) {
    install(ContentNegotiation) { json(TribeJson) }
    install(StatusPages) {
        exception<RegistryException> { call, cause ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(cause.message ?: "Некорректный запрос"))
        }
        exception<IllegalArgumentException> { call, cause ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(cause.message ?: "Некорректный запрос"))
        }
        exception<IllegalStateException> { call, cause ->
            call.respond(HttpStatusCode.Conflict, ErrorResponse(cause.message ?: "Действие сейчас невозможно"))
        }
        exception<BadRequestException> { call, cause ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(cause.message ?: "Некорректный запрос"))
        }
        exception<Throwable> { call, cause ->
            // Клиент закрыл соединение (IDE закрыта, поток событий оборван) — это не ошибка ядра
            if (cause is kotlinx.coroutines.CancellationException || cause is io.ktor.util.cio.ChannelWriteException) {
                log.debug("Клиент закрыл соединение: {}", cause.message)
                return@exception
            }
            log.error("Ошибка обработки запроса", cause)
            call.respond(HttpStatusCode.InternalServerError, ErrorResponse(cause.message ?: cause.javaClass.simpleName))
        }
    }
    install(bearerAuth(ctx.token, ctx.activity))

    routing {
        knowledgeRoutes(ctx.engine)

        get(ApiPaths.HEALTH) {
            call.respond(
                HealthResponse(
                    version = ctx.version,
                    state = if (ctx.activity.isBusy || ctx.engine.isBusy) CoreState.BUSY else CoreState.READY,
                    uptimeSeconds = (System.nanoTime() - ctx.startedAtNanos) / 1_000_000_000,
                )
            )
        }

        // Сигнал присутствия: сам запрос уже сбросил отсчёт простоя
        post(ApiPaths.PRESENCE) { call.respond(HttpStatusCode.NoContent) }

        post(ApiPaths.SHUTDOWN) {
            call.respond(HttpStatusCode.Accepted)
            ctx.requestShutdown()
        }

        get(ApiPaths.SETTINGS) { call.respond(ctx.settings.get()) }

        put(ApiPaths.SETTINGS) {
            val settings = call.receive<Settings>()
            ctx.settings.put(settings)
            // Ключ эмбеддингов мог измениться вместе с настройками — модель пересоздастся при следующем обращении
            call.respond(settings)
        }

        post(ApiPaths.SECRETS) {
            ctx.secrets.update(call.receive<SecretsRequest>().apiKeys)
            call.respond(HttpStatusCode.NoContent)
        }

        post(ApiPaths.PROVIDERS_TEST) {
            val request = call.receive<ProviderTestRequest>()
            call.respond(ctx.activity.track { ctx.chat.testProvider(request.model, request.apiKey) })
        }

        post(dev.tribeknows.protocol.GenerationPaths.GENERATE) {
            val request = call.receive<dev.tribeknows.protocol.GenerateRequest>()
            val engine = ctx.engine
            call.response.header(HttpHeaders.CacheControl, "no-cache")
            call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
                ctx.activity.track {
                    engine.codegen.generate(request).collect { event ->
                        writeStringUtf8("data: ${TribeJson.encodeToString(dev.tribeknows.protocol.GenerateEvent.serializer(), event)}\n\n")
                        flush()
                    }
                }
            }
        }

        post(ApiPaths.CHAT) {
            val request = call.receive<ChatRequest>()
            call.response.header(HttpHeaders.CacheControl, "no-cache")
            call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
                ctx.activity.track {
                    // Клиент отключился — запись бросит исключение, и запрос к модели отменится
                    ctx.engine.agent.chat(request).collect { event ->
                        writeStringUtf8("data: ${TribeJson.encodeToString(ChatEvent.serializer(), event)}\n\n")
                        flush()
                    }
                }
            }
        }
    }
}
