package dev.tribeknows.plugin.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListTableModel
import com.intellij.util.ui.UIUtil
import dev.tribeknows.plugin.core.TribeCoreService
import dev.tribeknows.protocol.CoreEvent
import dev.tribeknows.protocol.IndexInfo
import dev.tribeknows.protocol.Job
import dev.tribeknows.protocol.JobState
import dev.tribeknows.protocol.Source
import dev.tribeknows.protocol.SourceStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JProgressBar
import javax.swing.JTable
import javax.swing.Timer
import javax.swing.table.TableCellRenderer

/**
 * Вкладка «Индексация» (FR-2.5, FR-4.4): очередь загрузки с прогрессом, пауза и отмена,
 * файлы с ошибками, загрузка встроенной модели и пересборка индексов после смены модели.
 */
class IndexingPanel(
    private val project: Project,
    private val scope: CoroutineScope,
    parent: Disposable,
) : JPanel(BorderLayout()), Disposable {

    private var paused = false
    private val jobsModel = ListTableModel<Job>(
        col("Задача") { it.title },
        col("Состояние") { stateText(it.state) },
        object : ColumnInfo<Job, Job>("Прогресс") {
            override fun valueOf(item: Job) = item
            override fun getRenderer(item: Job?): TableCellRenderer = ProgressRenderer
        },
        col("Сейчас") { it.current.orEmpty() },
    )
    /** TableView, а не JBTable: только он берёт отрисовщики из ColumnInfo (полоса прогресса). */
    private val jobsTable = com.intellij.ui.table.TableView(jobsModel).apply {
        emptyText.text = "Загрузок пока не было"
        columnModel.getColumn(0).preferredWidth = 300
    }
    private val failedModel = ListTableModel<Source>(
        colS("Документ") { it.fileName },
        colS("Ошибка") { it.error.orEmpty() },
    )
    private val failedTable = JBTable(failedModel).apply {
        emptyText.text = "Ошибок нет"
        columnModel.getColumn(1).preferredWidth = 500
    }

    private val banner = JPanel(VerticalLayout(JBUI.scale(4))).apply { border = JBUI.Borders.empty(4, 8) }
    private val downloadLabel = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }.shrinkable()
    private val rebuildLabel = JBLabel().apply { foreground = JBColor.ORANGE }.shrinkable()
    private val rebuildButton = JButton("Пересобрать индексы").apply { isVisible = false }
    private val reloadTimer = Timer(300) { reload() }.apply { isRepeats = false }
    /** Задачи только проекта базы знаний, к которому относится открытый проект IDE. */
    private val onlyThisProject = com.intellij.ui.components.JBCheckBox("Только этот проект", true).apply { isVisible = false }
    private var projectScopes: Set<dev.tribeknows.protocol.Scope>? = null
    private var allJobs: List<Job> = emptyList()

    init {
        Disposer.register(parent, this)
        shrinkable(PANEL_MIN_WIDTH)
        val toolbar = ActionManager.getInstance().createActionToolbar("TribeIndexing", DefaultActionGroup(
            object : AnAction() {
                override fun actionPerformed(e: AnActionEvent) {
                    val pause = !paused
                    scope.core(project, "TribeKnows: очередь") { it.pauseQueue(pause) }
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.text = if (paused) "Продолжить загрузку" else "Приостановить загрузку"
                    e.presentation.icon = if (paused) AllIcons.Actions.Resume else AllIcons.Actions.Pause
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            },
            object : AnAction("Отменить выбранную задачу", null, AllIcons.Actions.Cancel) {
                override fun actionPerformed(e: AnActionEvent) {
                    val job = selectedJob() ?: return
                    scope.core(project, "TribeKnows: отмена") { it.cancelJob(job.id) }
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = selectedJob()?.state.let { it == JobState.QUEUED || it == JobState.RUNNING }
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            },
            object : AnAction("Повторить загрузку файлов с ошибками", null, AllIcons.Actions.ForceRefresh) {
                override fun actionPerformed(e: AnActionEvent) {
                    val ids = failedModel.items.map { it.id }
                    scope.core(project, "TribeKnows: повтор") { c -> ids.forEach { c.reindexSource(it) } }
                }
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = failedModel.items.isNotEmpty()
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            },
            object : AnAction("Обновить", null, AllIcons.Actions.Refresh) {
                override fun actionPerformed(e: AnActionEvent) = reload()
            },
        ), true).apply { targetComponent = this@IndexingPanel }

        banner.add(downloadLabel)
        banner.add(JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { add(rebuildLabel); add(rebuildButton) })
        rebuildButton.addActionListener { rebuild() }

        onlyThisProject.addActionListener { applyFilter() }
        val top = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(toolbar.component, BorderLayout.CENTER)
                add(onlyThisProject, BorderLayout.EAST)
            }, BorderLayout.NORTH)
            add(banner, BorderLayout.CENTER)
        }
        val failed = JPanel(BorderLayout()).apply {
            add(JBLabel("Файлы с ошибками").apply { border = JBUI.Borders.empty(4, 8) }, BorderLayout.NORTH)
            add(JBScrollPane(failedTable), BorderLayout.CENTER)
        }
        add(top, BorderLayout.NORTH)
        add(JBSplitter(true, 0.6f).apply {
            firstComponent = JBScrollPane(jobsTable)
            secondComponent = failed
        }, BorderLayout.CENTER)

        reload()
        scope.launch {
            TribeCoreService.getInstance().events.collect { e ->
                withContext(Dispatchers.EDT) {
                    when (e) {
                        is CoreEvent.JobChanged -> upsert(e.job)
                        is CoreEvent.QueueChanged -> paused = e.paused
                        is CoreEvent.ModelDownload -> downloadLabel.text = if (e.finished) ""
                        else "Загрузка модели эмбеддингов ${e.model}: ${e.doneBytes / 1_000_000} из ${e.totalBytes / 1_000_000} МБ (один раз)"
                        is CoreEvent.SourceChanged, is CoreEvent.SourceDeleted, is CoreEvent.RegistryChanged -> reloadTimer.restart()
                        is CoreEvent.CodeIndexChanged, is CoreEvent.AnalysisFinished, is CoreEvent.LinksChanged -> Unit
                    }
                }
            }
        }
    }

    private fun reload() {
        val root = project.guessProjectDir()?.path
        scope.coreThen(project, "TribeKnows: индексация", { c ->
            val own = root?.let { runCatching { c.resolveService(it) }.getOrNull() }
            val scopes = own?.let { s -> setOf(dev.tribeknows.protocol.Scope.project(s.projectId)) + c.services(s.projectId).map { dev.tribeknows.protocol.Scope.service(it.id) } }
            Pair(Triple(c.queue(), c.sources().filter { it.status == SourceStatus.FAILED }, c.indexes()), scopes)
        }) { (data, scopes) ->
            val (queue, failed, indexes) = data
            paused = queue.paused
            projectScopes = scopes
            onlyThisProject.isVisible = scopes != null
            allJobs = queue.jobs
            failedModel.items = failed.filter { scopes == null || !onlyThisProject.isSelected || it.scope in scopes }
            applyFilter()
            showRebuild(indexes)
        }
    }

    private fun applyFilter() {
        val scopes = projectScopes
        jobsModel.items = if (scopes == null || !onlyThisProject.isSelected) allJobs else allJobs.filter { it.scope == null || it.scope in scopes }
    }

    /** События приходят по одной задаче: обновляем строку, не перечитывая весь список. */
    private fun upsert(job: Job) {
        val items = allJobs.toMutableList()
        val i = items.indexOfFirst { it.id == job.id }
        if (i >= 0) items[i] = job else items.add(0, job)
        allJobs = items
        applyFilter()
        if (job.state == JobState.DONE || job.state == JobState.FAILED) reloadTimer.restart()
    }

    private fun showRebuild(indexes: List<IndexInfo>) {
        val stale = indexes.filter { it.needsRebuild }
        rebuildButton.isVisible = stale.isNotEmpty()
        rebuildLabel.text = if (stale.isEmpty()) ""
        else "Модель эмбеддингов изменилась: индексы областей (${stale.size}) построены моделью ${stale.first().embeddingModel}. " +
            "Пока индекс не пересобран, работает только полнотекстовый поиск.  "
    }

    private fun rebuild() {
        val ok = Messages.showYesNoDialog(
            project,
            "Все документы затронутых областей будут заново разобраны и пересчитаны новой моделью. Это может занять несколько минут.",
            "Пересобрать индексы",
            "Пересобрать",
            "Отмена",
            null,
        )
        if (ok == Messages.YES) scope.core(project, "TribeKnows: пересборка") { it.rebuildIndexes() }
    }

    private fun selectedJob(): Job? = jobsTable.selectedRow.takeIf { it >= 0 }?.let { jobsModel.getItem(jobsTable.convertRowIndexToModel(it)) }

    override fun dispose() {
        reloadTimer.stop()
    }

    /**
     * Прогресс задачи: текст цветом таблицы и тонкая полоса под ним. Стандартный JProgressBar
     * в выделенной строке рисует текст почти цветом фона, и его не прочитать.
     */
    private object ProgressRenderer : JPanel(), TableCellRenderer {
        private var fraction = 0.0
        private var text = ""
        private var failed = false

        override fun getTableCellRendererComponent(table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int): Component {
            val job = value as? Job
            val handled = (job?.done ?: 0) + (job?.failed ?: 0)
            val total = job?.total ?: 0
            fraction = if (total > 0) handled.toDouble() / total else if (job?.state == JobState.DONE) 1.0 else 0.0
            failed = (job?.failed ?: 0) > 0
            text = when {
                job == null -> ""
                total == 0 -> if (job.state == JobState.DONE) "готово" else "…"
                else -> "$handled из $total" + if (job.failed > 0) ", ошибок: ${job.failed}" else ""
            }
            background = if (isSelected) table.selectionBackground else table.background
            foreground = if (isSelected) table.selectionForeground else table.foreground
            font = table.font
            return this
        }

        override fun paintComponent(g: java.awt.Graphics) {
            val g2 = g.create() as java.awt.Graphics2D
            try {
                g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = background
                g2.fillRect(0, 0, width, height)
                val pad = JBUI.scale(4)
                val barHeight = JBUI.scale(3)
                val barY = height - barHeight - JBUI.scale(2)
                g2.color = JBColor(0xD5DAE1, 0x3C3F45)
                g2.fillRoundRect(pad, barY, width - 2 * pad, barHeight, barHeight, barHeight)
                g2.color = if (failed) JBColor(0xE5A100, 0xD9A343) else JBColor(0x3574F0, 0x548AF7)
                g2.fillRoundRect(pad, barY, ((width - 2 * pad) * fraction).toInt(), barHeight, barHeight, barHeight)
                g2.color = foreground
                g2.font = font
                val fm = g2.fontMetrics
                g2.drawString(text, pad, (barY - fm.height) / 2 + fm.ascent)
            } finally {
                g2.dispose()
            }
        }
    }

    companion object {
        fun stateText(s: JobState) = when (s) {
            JobState.QUEUED -> "в очереди"
            JobState.RUNNING -> "идёт"
            JobState.DONE -> "готово"
            JobState.FAILED -> "с ошибками"
            JobState.CANCELLED -> "отменено"
        }

        private fun col(name: String, value: (Job) -> String) = object : ColumnInfo<Job, String>(name) {
            override fun valueOf(item: Job) = value(item)
        }

        private fun colS(name: String, value: (Source) -> String) = object : ColumnInfo<Source, String>(name) {
            override fun valueOf(item: Source) = value(item)
        }
    }
}
