package dev.tribeknows.plugin.generate

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.progress.runBlockingCancellable
import com.intellij.openapi.project.Project
import dev.tribeknows.plugin.core.TribeCoreService
import dev.tribeknows.plugin.ui.notifyError
import dev.tribeknows.protocol.ChangeSet
import dev.tribeknows.protocol.GenerateEvent
import dev.tribeknows.protocol.GenerateRequest

/**
 * Генерация в фоне с прогрессом и отменой. Готовый набор изменений показывается в [ChangeSetDialog];
 * на диск ничего не пишется, пока пользователь не нажмёт «Применить» (FR-7.4).
 */
object GenerationRunner {
    fun run(project: Project, request: GenerateRequest, title: String) {
        object : Task.Backgroundable(project, title, true) {
            private var result: ChangeSet? = null
            private var error: String? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                indicator.text = "Подбор образцов и заметок…"
                var planned = 0
                var written = 0
                val service = TribeCoreService.getInstance()
                val client = runBlockingCancellable { service.client() }
                try {
                    client.generate(request) { event ->
                        indicator.checkCanceled()
                        when (event) {
                            is GenerateEvent.Started -> indicator.text = event.title
                            is GenerateEvent.Planned -> {
                                planned = event.files.size
                                indicator.text2 = "Файлов в плане: $planned"
                            }
                            is GenerateEvent.Progress -> {
                                indicator.text2 = event.text
                                if (planned > 0) indicator.fraction = written.toDouble() / planned
                                written++
                            }
                            is GenerateEvent.FileReady, is GenerateEvent.Context -> Unit
                            is GenerateEvent.Done -> result = event.changeSet
                            is GenerateEvent.Error -> error = event.message
                        }
                    }
                } catch (e: ProcessCanceledException) {
                    throw e
                } catch (e: Exception) {
                    service.reportFailure(client, e)
                    error = e.message ?: e.javaClass.simpleName
                }
            }

            override fun onSuccess() {
                error?.let {
                    notifyError(project, "TribeKnows: генерация", it)
                    return
                }
                val set = result ?: return
                if (set.files.isEmpty()) {
                    notifyError(project, "TribeKnows: генерация", "Модель не предложила ни одного файла")
                    return
                }
                ApplicationManager.getApplication().invokeLater { ChangeSetDialog(project, set).show() }
            }
        }.queue()
    }
}
