package dev.tribeknows.plugin.ui

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import dev.tribeknows.plugin.TribeBundle
import dev.tribeknows.plugin.core.TribeCoreService
import kotlinx.coroutines.CoroutineScope

/** Область корутин, живущая вместе с проектом. */
@Service(Service.Level.PROJECT)
class TribeProjectScope(val scope: CoroutineScope)

/** Окно инструмента. На этапе 0 — одна вкладка «Чат»; «База знаний» и «Индексация» добавятся позже. */
class TribeToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val chat = ChatPanel(project.service<TribeProjectScope>().scope, toolWindow.disposable)
        val content = ContentFactory.getInstance().createContent(chat, TribeBundle.message("chat.tab"), false)
        toolWindow.contentManager.addContent(content)
        TribeCoreService.getInstance().ensureStartedAsync()
    }

    companion object {
        const val ID = "TribeKnows"
    }
}
