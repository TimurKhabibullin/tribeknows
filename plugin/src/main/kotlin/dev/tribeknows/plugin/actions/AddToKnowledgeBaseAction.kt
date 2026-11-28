package dev.tribeknows.plugin.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import dev.tribeknows.plugin.ui.KnowledgePanel
import dev.tribeknows.plugin.ui.ScopeItem
import dev.tribeknows.plugin.ui.TribeProjectScope
import dev.tribeknows.plugin.ui.coreThen
import dev.tribeknows.plugin.ui.notifyInfo

/** «Добавить в базу знаний TribeKnows» в контекстном меню файлов и вкладок редактора (FR-2.7, FR-10.4). */
class AddToKnowledgeBaseAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val files = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)
        e.presentation.isEnabledAndVisible = e.project != null && files != null && files.any { it.isInLocalFileSystem }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val paths = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY).orEmpty().filter { it.isInLocalFileSystem }.map { it.path }
        if (paths.isEmpty()) return
        val scope = project.service<TribeProjectScope>().scope
        scope.coreThen(project, "TribeKnows", { ScopeItem.all(it) }) { items ->
            if (items.isEmpty()) {
                notifyInfo(project, "TribeKnows", "Сначала создайте проект: окно TribeKnows → вкладка «База знаний».")
                return@coreThen
            }
            val step = object : BaseListPopupStep<ScopeItem>("Добавить в базу знаний", items) {
                override fun getTextFor(value: ScopeItem) = value.label
                override fun onChosen(selectedValue: ScopeItem, finalChoice: Boolean): PopupStep<*>? {
                    doFinalStep { KnowledgePanel.upload(project, scope, selectedValue.scope!!, paths) }
                    return FINAL_CHOICE
                }
            }
            JBPopupFactory.getInstance().createListPopup(step).showCenteredInCurrentWindow(project)
        }
    }
}
