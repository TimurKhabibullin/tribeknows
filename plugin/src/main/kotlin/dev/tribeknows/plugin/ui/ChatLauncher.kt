package dev.tribeknows.plugin.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import dev.tribeknows.plugin.TribeBundle
import dev.tribeknows.protocol.IdeContext
import java.util.WeakHashMap

/** Открывает вкладку «Чат» и задаёт в ней вопрос — для действий в редакторе. */
object ChatLauncher {
    private val panels = WeakHashMap<Project, ChatPanel>()

    fun register(project: Project, panel: ChatPanel) {
        synchronized(panels) { panels[project] = panel }
    }

    fun unregister(project: Project, panel: ChatPanel) {
        synchronized(panels) { if (panels[project] === panel) panels.remove(project) }
    }

    fun ask(project: Project, question: String, ide: IdeContext?) {
        val window = ToolWindowManager.getInstance(project).getToolWindow(TribeToolWindowFactory.ID) ?: return
        window.show {
            val content = window.contentManager.contents.firstOrNull { it.displayName == TribeBundle.message("chat.tab") }
            content?.let { window.contentManager.setSelectedContent(it) }
            synchronized(panels) { panels[project] }?.ask(question, ide)
        }
    }
}
