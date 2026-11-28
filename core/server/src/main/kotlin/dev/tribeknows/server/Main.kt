package dev.tribeknows.server

import dev.tribeknows.engine.TribePaths
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

const val EXIT_ALREADY_RUNNING = 3

fun coreVersion(): String =
    object {}.javaClass.getResourceAsStream("/tribe-version.txt")?.use { it.readBytes().decodeToString().trim() } ?: "dev"

/**
 * Точка входа ядра.
 *   tribe serve [--idle-seconds N]   запустить ядро (команда по умолчанию)
 *   tribe mcp                        MCP-сервер по stdio для внешних агентов (Claude Code и др.)
 *   tribe version                    показать версию
 */
fun main(args: Array<String>) {
    val paths = TribePaths.default()
    // До первого обращения к логгеру: иначе logback создаст каталоги сам, с правами по умолчанию
    paths.ensureDirs()
    System.setProperty("tribe.log.dir", paths.logDir.toString())
    // У посредника свой журнал: ядро и посредник — разные процессы
    if (args.firstOrNull() == "mcp") System.setProperty("tribe.log.name", "mcp-proxy")

    when (args.firstOrNull() ?: "serve") {
        "version", "--version" -> println(coreVersion())
        "serve" -> serve(paths, args.drop(1))
        "mcp" -> {
            // stdout принадлежит протоколу; журнал пишется в файл и stderr
            McpStdioProxy(paths).run(generateSequence { readlnOrNull() })
        }
        else -> {
            System.err.println("Неизвестная команда: ${args.first()}. Доступно: serve, mcp, version")
            exitProcess(2)
        }
    }
}

private fun serve(paths: TribePaths, args: List<String>) {
    val idleSeconds = args.indexOf("--idle-seconds").takeIf { it >= 0 }?.let { args.getOrNull(it + 1)?.toLongOrNull() }
    val server = CoreServer(paths, coreVersion(), idleSeconds?.seconds ?: 15.minutes)
    try {
        server.start()
    } catch (e: AlreadyRunningException) {
        System.err.println(e.message)
        exitProcess(EXIT_ALREADY_RUNNING)
    }
    Runtime.getRuntime().addShutdownHook(Thread({ server.stop() }, "tribe-shutdown"))
    server.awaitStop()
    exitProcess(0)
}
