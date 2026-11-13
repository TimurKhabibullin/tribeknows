package dev.tribeknows.plugin.settings

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import dev.tribeknows.protocol.ProviderKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Ключи API в системном хранилище паролей IDE (Keychain, KWallet, KeePass). */
object TribeSecrets {
    /** Провайдеры, которым нужен ключ. Ollama ключ не использует. */
    val KEYED: List<ProviderKind> =
        listOf(ProviderKind.ANTHROPIC, ProviderKind.OPENAI, ProviderKind.GEMINI, ProviderKind.OPENAI_COMPATIBLE)

    private fun attributes(kind: ProviderKind) =
        CredentialAttributes(generateServiceName("TribeKnows", kind.name))

    suspend fun loadAll(): Map<ProviderKind, String> = withContext(Dispatchers.IO) {
        // Пустая строка для отсутствующего ключа удаляет его и в ядре
        KEYED.associateWith { PasswordSafe.instance.getPassword(attributes(it)).orEmpty() }
    }

    suspend fun save(kind: ProviderKind, key: String?) = withContext(Dispatchers.IO) {
        PasswordSafe.instance.setPassword(attributes(kind), key?.takeIf { it.isNotBlank() })
    }
}
