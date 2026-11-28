package dev.tribeknows.plugin.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import dev.tribeknows.plugin.ui.AnalyzeDialog
import dev.tribeknows.plugin.ui.TribeProjectScope

/** Мастер инициализации (FR-10.2): регистрация сервиса открытого проекта и анализ с созданием заметок. */
class InitServiceAction : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        AnalyzeDialog.initialize(project, project.service<TribeProjectScope>().scope)
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
