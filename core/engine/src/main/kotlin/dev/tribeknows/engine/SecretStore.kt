package dev.tribeknows.engine

import dev.tribeknows.protocol.ProviderKind
import java.util.concurrent.ConcurrentHashMap

/**
 * Ключи API. Живут только в памяти процесса: плагин передаёт их после запуска ядра.
 * Без IDE ключи берутся из переменных окружения.
 */
class SecretStore(private val env: (String) -> String? = System::getenv) {
    private val keys = ConcurrentHashMap<ProviderKind, String>()

    fun update(apiKeys: Map<ProviderKind, String>) {
        for ((kind, key) in apiKeys) {
            if (key.isBlank()) keys.remove(kind) else keys[kind] = key.trim()
        }
    }

    fun apiKey(kind: ProviderKind): String? =
        keys[kind] ?: ENV_NAMES[kind].orEmpty().firstNotNullOfOrNull { env(it)?.takeIf(String::isNotBlank) }

    companion object {
        val ENV_NAMES: Map<ProviderKind, List<String>> = mapOf(
            ProviderKind.ANTHROPIC to listOf("ANTHROPIC_API_KEY"),
            ProviderKind.OPENAI to listOf("OPENAI_API_KEY"),
            ProviderKind.GEMINI to listOf("GEMINI_API_KEY", "GOOGLE_API_KEY"),
            ProviderKind.OPENAI_COMPATIBLE to listOf("TRIBE_OPENAI_COMPATIBLE_API_KEY"),
        )
    }
}
