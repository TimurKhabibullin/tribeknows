package dev.tribeknows.plugin.settings

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import dev.tribeknows.plugin.core.CoreLauncher
import dev.tribeknows.plugin.core.TribeCoreService
import java.io.File

/** Готовая конфигурация подключения ядра к внешним агентам (FR-8.3). */
object McpConfig {
    /** Java и JAR-файлы ядра из установленного плагина. Путь меняется при обновлении IDE или плагина. */
    fun stdioCommand(): List<String>? {
        val plugin = PluginManagerCore.getPlugin(PluginId.getId(TribeCoreService.PLUGIN_ID)) ?: return null
        val lib = plugin.pluginPath.resolve("core").resolve("lib")
        return listOf(CoreLauncher.currentJava().toString(), "-cp", lib.toString() + File.separator + "*", CoreLauncher.MAIN_CLASS, "mcp")
    }

    fun claudeCodeCommand(): String {
        val cmd = stdioCommand() ?: return "Плагин не найден среди загруженных"
        return "claude mcp add --scope user tribeknows -- " + cmd.joinToString(" ") { quote(it) }
    }

    private fun quote(s: String) = if (s.any { it.isWhitespace() || it == '*' }) "\"$s\"" else s
}
