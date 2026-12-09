package dev.tribeknows.plugin.generate

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.DiffRequestPanel
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.CheckBoxList
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.tribeknows.protocol.ChangeSet
import dev.tribeknows.protocol.FileAction
import dev.tribeknows.protocol.FileChange
import dev.tribeknows.protocol.FileProblem
import dev.tribeknows.protocol.GenerateRequest
import dev.tribeknows.protocol.GenerationKind
import dev.tribeknows.protocol.UsedSourceKind
import java.awt.BorderLayout
import java.awt.event.ActionEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Набор изменений (FR-7.3, FR-7.7): файлы с флажками, diff выбранного файла, найденные проблемы
 * и на что опиралась генерация. Применяются только отмеченные файлы, одной отменяемой операцией.
 */
class ChangeSetDialog(private val project: Project, private val set: ChangeSet) : DialogWrapper(project, true) {
    private val list = CheckBoxList<FileChange>()
    private val diff: DiffRequestPanel = DiffManager.getInstance().createRequestPanel(project, disposable, null)
    private val problems = JBTextArea(3, 0).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        foreground = JBColor.ORANGE
        border = JBUI.Borders.empty(4)
    }

    private val fixAction = object : AbstractAction("Исправить проблемы") {
        override fun actionPerformed(e: ActionEvent) {
            close(CANCEL_EXIT_CODE)
            val found = set.files.flatMap { f -> f.problems.map { FileProblem(f.path, null, it) } }
            GenerationRunner.run(project, GenerateRequest(GenerationKind.FIX, serviceId = set.serviceId, previous = set, problems = found), "TribeKnows: исправление")
        }
    }

    init {
        title = "TribeKnows: ${set.title}"
        list.selectionMode = javax.swing.ListSelectionModel.SINGLE_SELECTION
        set.files.forEach { list.addItem(it, label(it), true) }
        list.addListSelectionListener { show(list.selectedValue as? FileChange) }
        list.setCheckBoxListListener { _, _ -> updateOk() }
        fixAction.isEnabled = set.files.any { it.problems.isNotEmpty() }
        setOKButtonText("Применить")
        updateOk()
        init()
        list.selectedIndex = 0
    }

    private fun label(f: FileChange) = buildString {
        append(when (f.action) { FileAction.CREATE -> "+ "; FileAction.MODIFY -> "~ "; FileAction.DELETE -> "− " })
        append(f.path.substringAfterLast('/'))
        if (f.problems.isNotEmpty()) append("  ⚠ ").append(f.problems.size)
    }

    private fun selected(): List<FileChange> = set.files.filter { list.isItemSelected(it) }

    private fun updateOk() {
        val n = selected().size
        isOKActionEnabled = n > 0
        setOKButtonText(if (n == set.files.size) "Применить все" else "Применить выбранные ($n)")
    }

    private fun show(f: FileChange?) {
        if (f == null) return
        val factory = DiffContentFactory.getInstance()
        val type = FileTypeManager.getInstance().getFileTypeByFileName(f.path.substringAfterLast('/'))
        val current = Path.of(f.absolutePath).takeIf { Files.isRegularFile(it) }?.let { Files.readString(it) }
        diff.setRequest(
            SimpleDiffRequest(
                f.path,
                if (current != null) factory.create(project, current, type) else factory.createEmpty(),
                if (f.action == FileAction.DELETE) factory.createEmpty() else factory.create(project, f.content, type),
                if (current != null) "Сейчас" else "Файла ещё нет",
                if (f.action == FileAction.DELETE) "Файл будет удалён" else "Сгенерировано: ${f.purpose}",
            ),
        )
        problems.text = if (f.problems.isEmpty()) "" else "Предварительная проверка:\n" + f.problems.joinToString("\n") { "• $it" }
        problems.isVisible = f.problems.isNotEmpty()
    }

    override fun createCenterPanel(): JComponent {
        val used = set.used.groupBy { it.kind }
        val basis = buildString {
            append("<html><b>Опиралась на</b> (модель ").append(set.model ?: "—").append("):<br>")
            listOf(UsedSourceKind.NOTE to "заметки", UsedSourceKind.SAMPLE to "образцы", UsedSourceKind.TARGET to "цель", UsedSourceKind.DEPENDENCY to "зависимости").forEach { (k, name) ->
                used[k]?.let { items -> append(name).append(": ").append(items.joinToString(", ") { it.path.substringAfterLast('/') }).append("<br>") }
            }
            append("</html>")
        }
        val left = JPanel(BorderLayout()).apply {
            add(JBLabel("Файлы — отметьте, что применить").apply { border = JBUI.Borders.empty(4) }, BorderLayout.NORTH)
            add(JBScrollPane(list), BorderLayout.CENTER)
            add(JBLabel(basis).apply { border = JBUI.Borders.empty(6, 4); foreground = UIUtil.getContextHelpForeground() }, BorderLayout.SOUTH)
        }
        val right = JPanel(BorderLayout()).apply {
            add(diff.component, BorderLayout.CENTER)
            add(problems, BorderLayout.SOUTH)
        }
        return JBSplitter(false, 0.28f).apply {
            firstComponent = left
            secondComponent = right
            preferredSize = JBUI.size(1150, 720)
        }
    }

    override fun createLeftSideActions(): Array<Action> = arrayOf(fixAction)

    override fun doOKAction() {
        val files = selected()
        super.doOKAction()
        ChangeSetApplier.apply(project, set, files)
    }

    override fun getDimensionServiceKey() = "TribeKnows.ChangeSetDialog"
}
