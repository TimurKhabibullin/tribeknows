package dev.tribeknows.plugin.settings

import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.ui.DialogPanel
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.UIUtil
import dev.tribeknows.plugin.TribeBundle
import dev.tribeknows.plugin.core.TribeCoreService
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.ProviderTestRequest
import dev.tribeknows.protocol.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JComboBox

/**
 * Страница Settings → Tools → TribeKnows. Настройки хранит ядро (`~/.tribe/config.yaml`),
 * чтобы они действовали и без IDE; ключи — хранилище паролей IDE.
 */
class TribeConfigurable : BoundConfigurable("TribeKnows") {
    private val providerBox = JComboBox(DefaultComboBoxModel(ProviderKind.entries.toTypedArray())).apply {
        renderer = SimpleListCellRenderer.create("") { TribeBundle.message("provider.${it.name}") }
    }
    private val modelField = JBTextField()
    private val baseUrlField = JBTextField()
    private val privacyLabel = JBLabel()
    private val testResult = JBLabel()
    private val keyFields: Map<ProviderKind, JBPasswordField> = TribeSecrets.KEYED.associateWith { JBPasswordField() }

    /** Настройки и набор сохранённых ключей на момент загрузки — чтобы понять, что изменилось. */
    private var loaded: Settings = Settings()
    private var savedKeys: Set<ProviderKind> = emptySet()
    private var ready = false
    private var job: Job? = null
    private var testButton: JButton? = null

    override fun createPanel(): DialogPanel {
        providerBox.addActionListener { updatePrivacyNote() }
        return panel {
            group(TribeBundle.message("settings.group.chat")) {
                row(TribeBundle.message("settings.provider")) { cell(providerBox) }
                row(TribeBundle.message("settings.model")) {
                    cell(modelField).align(AlignX.FILL).comment(TribeBundle.message("settings.model.comment"))
                }
                row(TribeBundle.message("settings.baseUrl")) {
                    cell(baseUrlField).align(AlignX.FILL).comment(TribeBundle.message("settings.baseUrl.comment"))
                }
                row { cell(privacyLabel) }
                row {
                    testButton = button(TribeBundle.message("settings.test")) { testConnection() }.component
                    cell(testResult)
                }
            }
            group(TribeBundle.message("settings.group.keys")) {
                for ((kind, field) in keyFields) {
                    row(TribeBundle.message("provider.${kind.name}") + ":") { cell(field).align(AlignX.FILL) }
                }
                row { comment(TribeBundle.message("settings.keys.comment")) }
            }
        }
    }

    private fun selectedProvider(): ProviderKind = providerBox.selectedItem as ProviderKind

    private fun updatePrivacyNote() {
        val local = selectedProvider().isLocal
        privacyLabel.text = TribeBundle.message(if (local) "settings.local.note" else "settings.cloud.warning")
        privacyLabel.foreground = if (local) UIUtil.getContextHelpForeground() else UIUtil.getErrorForeground()
    }

    private fun formModel(): ModelSettings? {
        val model = modelField.text.trim()
        if (model.isEmpty()) return null
        return ModelSettings(
            provider = selectedProvider(),
            model = model,
            baseUrl = baseUrlField.text.trim().takeIf { it.isNotEmpty() },
            temperature = loaded.chat?.temperature,
            maxOutputTokens = loaded.chat?.maxOutputTokens,
        )
    }

    private fun typedKeys(): Map<ProviderKind, String> =
        keyFields.mapValues { String(it.value.password).trim() }.filterValues { it.isNotEmpty() }

    override fun isModified(): Boolean = ready && (formModel() != loaded.chat || typedKeys().isNotEmpty())

    /**
     * Все обращения к ядру и хранилищу паролей идут в фоне: страница настроек открывается
     * под блокировкой IDE, и ждать под ней запуска ядра или Keychain нельзя.
     */
    private fun inBackground(block: suspend () -> Unit) {
        job?.cancel()
        job = TribeCoreService.getInstance().scope.launch { block() }
    }

    /** Обновление формы из фона; `any` — потому что окно настроек модальное. */
    private suspend fun onUi(block: () -> Unit) =
        withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) { block() }

    private fun setReady(value: Boolean) {
        ready = value
        providerBox.isEnabled = value
        modelField.isEnabled = value
        baseUrlField.isEnabled = value
        testButton?.isEnabled = value
        keyFields.values.forEach { it.isEnabled = value }
    }

    override fun reset() {
        setReady(false)
        showStatus(null, TribeBundle.message("settings.loading"))
        inBackground {
            try {
                val client = TribeCoreService.getInstance().client()
                val settings = runInterruptible(Dispatchers.IO) { client.getSettings() }
                val keys = TribeSecrets.loadAll().filterValues { it.isNotEmpty() }.keys
                onUi {
                    loaded = settings
                    savedKeys = keys
                    fillForm()
                    showStatus(null, "")
                    setReady(true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onUi { showStatus(false, TribeBundle.message("settings.error.core", e.message ?: e.javaClass.simpleName)) }
            }
        }
    }

    private fun fillForm() {
        val chat = loaded.chat
        providerBox.selectedItem = chat?.provider ?: ProviderKind.ANTHROPIC
        modelField.text = chat?.model.orEmpty()
        baseUrlField.text = chat?.baseUrl.orEmpty()
        for ((kind, field) in keyFields) {
            field.text = ""
            field.emptyText.text = TribeBundle.message(if (kind in savedKeys) "settings.key.saved" else "settings.key.empty")
        }
        updatePrivacyNote()
    }

    private fun validated(): ModelSettings {
        val model = formModel() ?: throw ConfigurationException(TribeBundle.message("settings.error.model"))
        if (model.provider == ProviderKind.OPENAI_COMPATIBLE && model.baseUrl == null) {
            throw ConfigurationException(TribeBundle.message("settings.error.baseUrl"))
        }
        return model
    }

    override fun apply() {
        val model = validated()
        val keys = typedKeys()
        val previous = loaded
        val updated = loaded.copy(chat = model)
        // Форма считается сохранённой сразу; если запись в ядро не удастся, покажем ошибку и вернём прежнее состояние
        loaded = updated
        savedKeys = savedKeys + keys.keys
        for ((kind, field) in keyFields) {
            field.text = ""
            if (kind in savedKeys) field.emptyText.text = TribeBundle.message("settings.key.saved")
        }
        showStatus(null, TribeBundle.message("settings.saving"))
        // Сохранение не привязано к окну: оно должно завершиться, даже если настройки закрыли кнопкой OK
        TribeCoreService.getInstance().scope.launch {
            try {
                val service = TribeCoreService.getInstance()
                for ((kind, key) in keys) TribeSecrets.save(kind, key)
                val client = service.client()
                runInterruptible(Dispatchers.IO) { client.putSettings(updated) }
                if (keys.isNotEmpty()) service.pushSecrets()
                onUi { showStatus(true, TribeBundle.message("settings.saved")) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val text = TribeBundle.message("settings.error.core", e.message ?: e.javaClass.simpleName)
                onUi {
                    loaded = previous
                    showStatus(false, text)
                }
                Notifications.Bus.notify(Notification("TribeKnows", "TribeKnows", text, NotificationType.ERROR))
            }
        }
    }

    /** Проверяет то, что сейчас в форме, включая только что введённый ключ: сохранять заранее не нужно. */
    private fun testConnection() {
        val model = try {
            validated()
        } catch (e: ConfigurationException) {
            showStatus(false, e.localizedMessage)
            return
        }
        val typedKey = typedKeys()[model.provider]
        testButton?.isEnabled = false
        showStatus(null, TribeBundle.message("settings.test.progress"))
        inBackground {
            val (ok, text) = try {
                val client = TribeCoreService.getInstance().client()
                val result = runInterruptible(Dispatchers.IO) { client.testProvider(ProviderTestRequest(model, typedKey)) }
                if (result.ok) true to TribeBundle.message("settings.test.ok", result.latencyMs ?: 0)
                else false to TribeBundle.message("settings.test.fail", result.message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false to TribeBundle.message("settings.error.core", e.message ?: e.javaClass.simpleName)
            }
            onUi {
                showStatus(ok, text)
                testButton?.isEnabled = true
            }
        }
    }

    override fun disposeUIResources() {
        job?.cancel()
        super.disposeUIResources()
    }

    /** [ok]: `true` — успех, `false` — ошибка, `null` — нейтральное сообщение о ходе работы. */
    private fun showStatus(ok: Boolean?, text: String) {
        testResult.text = text
        testResult.foreground = when (ok) {
            true -> UIUtil.getLabelSuccessForeground()
            false -> UIUtil.getErrorForeground()
            null -> UIUtil.getContextHelpForeground()
        }
    }
}
