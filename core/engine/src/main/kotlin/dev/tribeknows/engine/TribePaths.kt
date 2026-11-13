package dev.tribeknows.engine

import dev.tribeknows.protocol.TribeHome
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** Расположение данных TribeKnows. По умолчанию `~/.tribe`, переопределяется `TRIBE_HOME`. */
class TribePaths(val home: Path) {
    val configFile: Path get() = home.resolve("config.yaml")
    val descriptorFile: Path get() = TribeHome.descriptorFile(home)
    val runDir: Path get() = descriptorFile.parent
    val lockFile: Path get() = runDir.resolve("core.lock")
    val logDir: Path get() = TribeHome.logDir(home)

    /**
     * Создаёт каталоги. Каталог `run` с токеном ядра закрывается для всех, кроме владельца,
     * при каждом запуске — даже если его создал кто-то другой с правами по умолчанию.
     */
    fun ensureDirs() {
        for (dir in listOf(home, runDir, logDir)) {
            val created = !Files.isDirectory(dir)
            if (created) Files.createDirectories(dir)
            if (created || dir == runDir) restrictToOwner(dir, directory = true)
        }
    }

    companion object {
        fun default(): TribePaths = TribePaths(TribeHome.resolve())

        /** На Windows права POSIX недоступны: профиль пользователя уже закрыт от других. */
        fun restrictToOwner(path: Path, directory: Boolean = false) {
            try {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(if (directory) "rwx------" else "rw-------"))
            } catch (_: UnsupportedOperationException) {
            }
        }
    }
}
