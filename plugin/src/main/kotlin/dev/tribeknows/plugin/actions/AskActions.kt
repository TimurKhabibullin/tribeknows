package dev.tribeknows.plugin.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.tribeknows.plugin.core.IdeContexts
import dev.tribeknows.plugin.ui.ChatLauncher
import dev.tribeknows.protocol.IdeContext
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.JPanel

/**
 * Быстрый запрос (FR-6.5): поле ввода поверх редактора, ответ — во вкладке «Чат».
 * Контекст — открытый файл, выделение и метод под курсором.
 */
class QuickAskAction : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR)
        val ide = editor?.let { IdeContexts.of(project, it) }
        AskPopup.show(project, editor, ide, "")
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}

/** «Спросить о выделенном» (FR-6.5, FR-10.4): вопрос о выделенном коде с готовой формулировкой. */
class AskAboutSelectionAction : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val ide = IdeContexts.of(project, editor) ?: return
        AskPopup.show(project, editor, ide, "Объясни, что делает этот код и как он связан с остальным сервисом")
    }

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        e.presentation.isEnabledAndVisible = e.project != null && editor != null
        e.presentation.isEnabled = editor?.selectionModel?.hasSelection() == true
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}

private object AskPopup {
    fun show(project: Project, editor: Editor?, ide: IdeContext?, initial: String) {
        val field = JBTextField(initial, 50).apply { selectAll() }
        val hint = JBLabel(
            buildString {
                append("Enter — спросить, ответ появится во вкладке «Чат»")
                ide?.let { append(". Контекст: ").append(it.displayPath.substringAfterLast('/')) }
                ide?.symbol?.let { append(" › ").append(it) }
                ide?.selectionStartLine?.let { append(", строки ").append(it).append('–').append(ide.selectionEndLine ?: it) }
            },
        ).apply { foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.emptyTop(4) }
        val panel = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(8)
            add(field, BorderLayout.CENTER)
            add(hint, BorderLayout.SOUTH)
        }
        lateinit var popup: JBPopup
        field.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode != KeyEvent.VK_ENTER) return
                val question = field.text.trim()
                if (question.isEmpty()) return
                e.consume()
                popup.closeOk(null)
                ChatLauncher.ask(project, question, ide)
            }
        })
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, field)
            .setTitle("Спросить TribeKnows")
            .setRequestFocus(true)
            .setFocusable(true)
            .setMovable(true)
            .setResizable(true)
            .setCancelOnClickOutside(true)
            .createPopup()
        if (editor != null) popup.showInBestPositionFor(editor) else popup.showCenteredInCurrentWindow(project)
    }
}
