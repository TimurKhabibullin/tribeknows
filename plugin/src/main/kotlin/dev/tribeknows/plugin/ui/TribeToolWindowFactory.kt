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

/** Окно инструмента (FR-10.1): вкладки «Чат», «База знаний», «Индексация». */
class TribeToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val scope = project.service<TribeProjectScope>().scope
        val factory = ContentFactory.getInstance()
        val chat = ChatPanel(project, scope, toolWindow.disposable)
        toolWindow.contentManager.addContent(factory.createContent(chat, TribeBundle.message("chat.tab"), false))
        val knowledge = KnowledgePanel(project, scope, toolWindow.disposable)
        toolWindow.contentManager.addContent(factory.createContent(knowledge, "База знаний", false))
        val indexing = IndexingPanel(project, scope, toolWindow.disposable)
        toolWindow.contentManager.addContent(factory.createContent(indexing, "Индексация", false))
        // Инициализация сервиса — кнопкой в заголовке окна, с любой вкладки
        com.intellij.openapi.actionSystem.ActionManager.getInstance().getAction("TribeKnows.InitService")?.let { toolWindow.setTitleActions(listOf(it)) }
        TribeCoreService.getInstance().ensureStartedAsync()
    }

    companion object {
        const val ID = "TribeKnows"
    }
}
