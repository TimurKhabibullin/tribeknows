package dev.tribeknows.protocol

import java.nio.file.Path

/** Где лежат данные TribeKnows. Одинаковое правило для ядра и для клиентов, которые его ищут. */
object TribeHome {
    const val ENV = "TRIBE_HOME"
    const val PROPERTY = "tribe.home"

    /** `-Dtribe.home`, затем `TRIBE_HOME`, затем `~/.tribe`. */
    fun resolve(): Path {
        val custom = System.getProperty(PROPERTY) ?: System.getenv(ENV)
        val home = if (!custom.isNullOrBlank()) Path.of(custom) else Path.of(System.getProperty("user.home"), ".tribe")
        return home.toAbsolutePath().normalize()
    }

    fun descriptorFile(home: Path): Path = home.resolve("run").resolve("core.json")
    fun logDir(home: Path): Path = home.resolve("logs")
}
