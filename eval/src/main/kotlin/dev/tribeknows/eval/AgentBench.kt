package dev.tribeknows.eval

import dev.tribeknows.engine.Engine
import dev.tribeknows.engine.SecretStore
import dev.tribeknows.engine.TribePaths
import dev.tribeknows.llm.LangChain4jGateway
import dev.tribeknows.llm.embed.Embeddings
import dev.tribeknows.llm.embed.ModelDownloader
import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatMode
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.ServiceKind
import dev.tribeknows.protocol.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * Одна просьба агенту на настоящей модели: `./gradlew :eval:agentBench --args="<папка сервиса> <просьба> <provider:model>"`.
 * Печатает вызовы инструментов, ответ и набор изменений; в сервис ничего не пишет. Ключ облачного провайдера — TRIBE_API_KEY.
 */
@OptIn(ExperimentalPathApi::class)
fun main(args: Array<String>) {
    val root = Path.of(args[0]).toRealPath()
    val text = args[1]
    val (provider, model) = args.getOrElse(2) { "ollama:qwen2.5-coder:7b" }.split(":", limit = 2)
    val home = Files.createTempDirectory("tribe-agent")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val key = System.getenv("TRIBE_API_KEY")
    // TRIBE_AGENT_DEBUG=1 печатает аргументы вызовов: видно, что именно модель передаёт инструментам
    val debug = System.getenv("TRIBE_AGENT_DEBUG") == "1"
    val base = LangChain4jGateway()
    val gateway = object : dev.tribeknows.llm.LlmGateway by base {
        override fun chatStream(request: dev.tribeknows.llm.LlmRequest) = base.chatStream(request).onEach { e ->
            if (debug && e is dev.tribeknows.llm.LlmEvent.ToolCalls) e.calls.forEach { println("   [аргументы ${it.name}] ${it.arguments.take(1500)}") }
        }
    }
    val engine = Engine(TribePaths(home), gateway, SecretStore { key }, scope, embeddingFactory = { s, k ->
        Embeddings.create(s, k, ModelDownloader(Path.of(System.getProperty("user.home"), ".tribe", "models")) { _, _, _, _ -> })
    })
    try {
        val settings = ModelSettings(ProviderKind.valueOf(provider.uppercase()), model)
        engine.settings.put(Settings(chat = settings, codegen = settings))
        val p = engine.registry.createProject("Bench")
        val s = engine.registry.createService(p.id, root.fileName.toString(), root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
        Thread.sleep(500)
        while (engine.ingestion.isBusy) Thread.sleep(200)
        val started = System.nanoTime()
        runBlocking {
            engine.agent.chat(ChatRequest(listOf(ChatMessage(ChatRole.USER, text)), serviceId = s.id, mode = ChatMode.AUTO)).collect { e ->
                when (e) {
                    is ChatEvent.Mode -> println("[режим] ${e.mode}" + if (e.byModel) " (модель)" else "")
                    is ChatEvent.ToolCall -> println("[вызов] ${e.summary}")
                    is ChatEvent.ToolResult -> println("   ${if (e.ok) "ok" else "ОШИБКА"}: ${e.summary}")
                    is ChatEvent.Delta -> print(e.text)
                    is ChatEvent.Changes -> e.changeSet.files.forEach { f ->
                        println("\n[изменение] ${f.action} ${f.path}" + if (f.problems.isNotEmpty()) " — проблемы: ${f.problems}" else "")
                        println(f.content.lines().take(60).joinToString("\n") { "    $it" })
                    }
                    is ChatEvent.Done -> println("\n[готово] токены ${e.usage}, %.0f с".format((System.nanoTime() - started) / 1e9))
                    is ChatEvent.Error -> println("\n[ошибка] ${e.message}")
                    else -> Unit
                }
            }
        }
    } finally {
        scope.cancel()
        engine.close()
        home.deleteRecursively()
    }
}
