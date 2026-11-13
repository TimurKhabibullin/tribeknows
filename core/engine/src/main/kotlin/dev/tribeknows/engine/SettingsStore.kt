package dev.tribeknows.engine

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import dev.tribeknows.protocol.Settings
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Глобальные настройки в `config.yaml`. Ключей API здесь нет и быть не должно. */
class SettingsStore(private val paths: TribePaths) {
    private val yaml = Yaml(configuration = YamlConfiguration(strictMode = false, encodeDefaults = false))

    @Volatile
    private var cached: Settings? = null

    @Synchronized
    fun get(): Settings {
        cached?.let { return it }
        val file = paths.configFile
        val loaded = if (Files.isRegularFile(file)) {
            val text = Files.readString(file)
            if (text.isBlank()) Settings() else yaml.decodeFromString(Settings.serializer(), text)
        } else Settings()
        cached = loaded
        return loaded
    }

    @Synchronized
    fun put(settings: Settings) {
        paths.ensureDirs()
        val tmp = paths.configFile.resolveSibling("config.yaml.tmp")
        Files.writeString(tmp, yaml.encodeToString(Settings.serializer(), settings))
        Files.move(tmp, paths.configFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        cached = settings
    }
}
