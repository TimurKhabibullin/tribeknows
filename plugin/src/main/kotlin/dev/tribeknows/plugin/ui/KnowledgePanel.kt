package dev.tribeknows.plugin.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.PopupHandler
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.table.JBTable
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListTableModel
import com.intellij.util.ui.UIUtil
import dev.tribeknows.plugin.core.CoreClient
import dev.tribeknows.plugin.core.TribeCoreService
import dev.tribeknows.protocol.AddSourcesResponse
import dev.tribeknows.protocol.CodeIndexInfo
import dev.tribeknows.protocol.NoteStatus
import dev.tribeknows.protocol.CoreEvent
import dev.tribeknows.protocol.LinkStatus
import dev.tribeknows.protocol.Job
import dev.tribeknows.protocol.JobState
import dev.tribeknows.protocol.JobType
import dev.tribeknows.protocol.CreateServiceRequest
import dev.tribeknows.protocol.DiscoverResponse
import dev.tribeknows.protocol.Project as TribeProject
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.ScopeKind
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.ServiceKind
import dev.tribeknows.protocol.Source
import dev.tribeknows.protocol.SourceStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.datatransfer.DataFlavor
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.JComponent
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.ListSelectionModel
import javax.swing.Timer
import javax.swing.TransferHandler
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

/**
 * Вкладка «База знаний» (FR-10.1, FR-2.2, FR-2.6, FR-2.7): дерево проект → сервисы,
 * список документов выбранной области, загрузка через диалог и перетаскиванием.
 */
class KnowledgePanel(
    private val project: Project,
    private val scope: CoroutineScope,
    parent: Disposable,
) : JPanel(BorderLayout()), Disposable {

    private val root = DefaultMutableTreeNode("TribeKnows")
    private val treeModel = DefaultTreeModel(root)
    private val tree = Tree(treeModel).apply {
        isRootVisible = false
        showsRootHandles = true
        selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        cellRenderer = object : ColoredTreeCellRenderer() {
            override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
                when (val o = (value as? DefaultMutableTreeNode)?.userObject) {
                    is TribeProject -> {
                        icon = AllIcons.Nodes.Folder
                        append(o.name, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                        append("  общие документы проекта", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                    is Service -> {
                        icon = AllIcons.Nodes.Module
                        append(o.name)
                        append("  " + o.rootPath, SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                    is LinksNode -> {
                        icon = AllIcons.Hierarchy.Supertypes
                        append("Связи между сервисами")
                        val proposed = o.links.count { it.status == LinkStatus.PROPOSED }
                        val active = o.links.count { it.status != LinkStatus.REJECTED }
                        append("  $active", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        if (proposed > 0) append("  · ждут проверки: $proposed", SimpleTextAttributes.LINK_ATTRIBUTES)
                    }
                    is LinkNode -> {
                        icon = if (o.link.status == LinkStatus.CONFIRMED) AllIcons.Actions.Checked else AllIcons.Nodes.Related
                        val attrs = if (o.link.status == LinkStatus.REJECTED) SimpleTextAttributes.GRAYED_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES
                        append("${o.link.fromName} → ${o.link.toName}", attrs)
                        append("  ${o.link.kind.title()}: ${o.link.detail}  · ${LinksDialog.status(o.link)}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                    is NoteNode -> {
                        icon = AllIcons.FileTypes.Text
                        append(o.note.name + ".md")
                        when {
                            o.note.proposedPath != null -> append("  есть новая версия от анализа", SimpleTextAttributes.LINK_ATTRIBUTES)
                            o.note.status == NoteStatus.EDITED -> append("  правлена вручную", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                            o.note.status == NoteStatus.CUSTOM -> append("  своя заметка", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        }
                    }
                    else -> append(o?.toString().orEmpty())
                }
            }
        }
        emptyText.text = "Проектов пока нет"
        emptyText.appendSecondaryText("Создать проект", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { createProject() }
    }

    private val statusFilter = ComboBox(arrayOf("Все", "Готовы", "В очереди", "С ошибками")).shrinkable(60)
    private val sourcesModel = ListTableModel<Source>(
        column("Документ") { it.fileName },
        column("Состояние") { statusText(it.status) },
        column("Фрагменты") { if (it.status == SourceStatus.READY) it.chunkCount.toString() else "" },
        column("Изменён") { DATE.format(Date(it.updatedAt)) },
        column("Ошибка") { it.error.orEmpty() },
    )
    private val sourcesTable = JBTable(sourcesModel).apply {
        setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
        emptyText.text = "Выберите проект или сервис слева"
        columnModel.getColumn(0).preferredWidth = 260
        columnModel.getColumn(4).preferredWidth = 260
    }
    private val scopeTitle = JBLabel().apply { border = JBUI.Borders.empty(4, 8) }.shrinkable()
    /** Состояние индекса кода выбранного сервиса (FR-4.1). */
    private val codeLabel = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }.shrinkable()
    private val codeReindex = com.intellij.ui.components.ActionLink("Переиндексировать код") { reindexCode() }
    private val codeRow = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
        border = JBUI.Borders.empty(0, 0, 4, 0)
        add(codeLabel)
        add(codeReindex)
        isVisible = false
    }.shrinkable()
    private var allSources: List<Source> = emptyList()
    private val reloadTimer = Timer(400) { reloadSources() }.apply { isRepeats = false }

    // ---------- Плашка открытого проекта ----------

    private val bannerText = JBLabel().shrinkable()
    private val bannerButton = JButton()
    private var bannerAction: () -> Unit = {}
    private val banner = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(com.intellij.ui.JBColor.border()), JBUI.Borders.empty(6, 8))
        background = com.intellij.ui.JBColor.namedColor("Banner.infoBackground", com.intellij.ui.JBColor(0xE6EEF7, 0x25324D))
        add(bannerText, BorderLayout.CENTER)
        add(bannerButton, BorderLayout.EAST)
        isVisible = false
        bannerButton.addActionListener { bannerAction() }
    }.shrinkable()

    init {
        Disposer.register(parent, this)
        shrinkable(PANEL_MIN_WIDTH)
        val treeToolbar = ActionManager.getInstance().createActionToolbar("TribeKnowledgeTree", DefaultActionGroup(
            action("Новый проект", AllIcons.General.Add) { createProject() },
            action("Добавить сервис (папку репозитория или модули)", AllIcons.Nodes.Module) { addService() },
            action("Переименовать проект", AllIcons.Actions.Edit, { selectedProject() != null && selectedService() == null }) { renameProject() },
            action("Связи между сервисами проекта…", AllIcons.Hierarchy.Supertypes, { selectedProject() != null }) { openLinks() },
            action("Анализ сервиса: заметки об архитектуре, стиле, тестах…", AllIcons.Actions.Lightning, { selectedService() != null }) {
                selectedService()?.let { AnalyzeDialog.start(project, scope, it) }
            },
            action("Удалить проект или сервис", AllIcons.General.Remove, { selectedNode().let { it is TribeProject || it is Service } }) { deleteSelected() },
            action("Обновить", AllIcons.Actions.Refresh) { reloadTree() },
        ), true).apply { targetComponent = tree }

        val sourcesToolbar = ActionManager.getInstance().createActionToolbar("TribeKnowledgeSources", DefaultActionGroup(
            action("Загрузить документы", AllIcons.Actions.Upload, { selectedScope() != null }) { chooseAndUpload() },
            action("Открыть", AllIcons.Actions.MenuOpen, { selectedSources().size == 1 }) { openSelected() },
            action("Переиндексировать", AllIcons.Actions.ForceRefresh, { selectedSources().isNotEmpty() }) { reindexSelected() },
            action("Перенести в другую область", AllIcons.Actions.Forward, { selectedSources().isNotEmpty() }) { moveSelected() },
            action("Удалить из базы знаний", AllIcons.General.Remove, { selectedSources().isNotEmpty() }) { deleteSources() },
        ), true).apply { targetComponent = sourcesTable }

        val left = JPanel(BorderLayout()).apply {
            add(treeToolbar.component, BorderLayout.NORTH)
            add(JBScrollPane(tree), BorderLayout.CENTER)
        }.shrinkable(80)
        val filterRow = JPanel(BorderLayout()).apply {
            add(sourcesToolbar.component, BorderLayout.WEST)
            add(JPanel(BorderLayout()).apply { add(JBLabel("Показать: "), BorderLayout.WEST); add(statusFilter, BorderLayout.CENTER) }, BorderLayout.EAST)
        }.shrinkable()
        val hint = JBLabel("Перетащите файлы или папки сюда: PDF, DOC/DOCX, HTML, MHTML, webarchive, Markdown, TXT").apply {
            foreground = UIUtil.getContextHelpForeground()
            border = JBUI.Borders.empty(4, 8)
        }.shrinkable()
        val right = JPanel(BorderLayout()).apply {
            add(JPanel(VerticalLayout(0)).apply { add(scopeTitle); add(codeRow); add(filterRow) }, BorderLayout.NORTH)
            add(JBScrollPane(sourcesTable), BorderLayout.CENTER)
            add(hint, BorderLayout.SOUTH)
        }.shrinkable(120)
        val splitter = JBSplitter(false, 0.35f).apply {
            firstComponent = left
            secondComponent = right
        }
        add(splitter, BorderLayout.CENTER)
        add(banner, BorderLayout.NORTH)

        tree.addTreeSelectionListener { reloadSources() }
        tree.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                if (e.clickCount != 2) return
                selectedNote()?.let { openNote(it) }
                if (selectedLinksNode()) openLinks()
            }
        })
        PopupHandler.installPopupMenu(tree, DefaultActionGroup(
            action("Открыть заметку", AllIcons.Actions.MenuOpen, { selectedNote() != null }) { selectedNote()?.let { openNote(it) } },
            action("Сравнить с новой версией…", AllIcons.Actions.Diff, { selectedNote()?.note?.proposedPath != null }) {
                selectedNote()?.let { n -> NoteReview.show(project, scope, n.serviceId, n.note) { reloadTree() } }
            },
            action("Связи между сервисами…", AllIcons.Hierarchy.Supertypes, { selectedProject() != null }) { openLinks() },
            action("Анализ сервиса…", AllIcons.Actions.Lightning, { selectedService() != null }) {
                selectedService()?.let { AnalyzeDialog.start(project, scope, it) }
            },
            toggle("Хранить заметки в git", { selectedService()?.keepNotesInGit }) { keep ->
                val s = selectedService() ?: return@toggle
                scope.core(project, "TribeKnows: настройки сервиса") { it.setKeepNotesInGit(s.id, keep) }
            },
            toggle("Только локальные модели", { if (selectedService() == null) selectedProject()?.localOnly else null }) { local ->
                val p = selectedProject() ?: return@toggle
                scope.core(project, "TribeKnows: настройки проекта") { it.setLocalOnly(p.id, local) }
            },
        ), "TribeKnowledgeTreePopup")
        statusFilter.addActionListener { applyFilter() }
        sourcesTable.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                if (e.clickCount == 2) openSelected()
            }
        })
        PopupHandler.installPopupMenu(sourcesTable, DefaultActionGroup(
            action("Открыть", AllIcons.Actions.MenuOpen) { openSelected() },
            action("Переиндексировать", AllIcons.Actions.ForceRefresh) { reindexSelected() },
            action("Перенести в другую область…", AllIcons.Actions.Forward) { moveSelected() },
            action("Удалить из базы знаний", AllIcons.General.Remove) { deleteSources() },
        ), "TribeKnowledgeSourcesPopup")

        installDrop(this)
        installDrop(sourcesTable)
        installDrop(tree)

        reloadTree()
        scope.launch {
            TribeCoreService.getInstance().events.collect { e ->
                withContext(Dispatchers.EDT) {
                    when (e) {
                        is CoreEvent.RegistryChanged -> reloadTree()
                        is CoreEvent.SourceChanged -> if (e.source.scope == selectedScope()) reloadTimer.restart()
                        is CoreEvent.SourceDeleted -> if (e.scope == selectedScope()) reloadTimer.restart()
                        is CoreEvent.CodeIndexChanged -> if (e.info.serviceId == selectedService()?.id) showCode(e.info)
                        is CoreEvent.AnalysisFinished -> analysisFinished(e.result)
                        is CoreEvent.LinksChanged -> linksChanged(e.projectId)
                        is CoreEvent.JobChanged -> if (e.job.type == JobType.CODE_INDEX && e.job.scope == selectedScope()) showCodeJob(e.job)
                        else -> Unit
                    }
                }
            }
        }
    }

    // ---------- Дерево ----------

    private fun reloadTree() {
        val selected = selectedScope()
        val projectDir = project.guessProjectDir()?.path
        scope.coreThen(project, "TribeKnows: база знаний", { c ->
            val own = projectDir?.let { runCatching { c.resolveService(it) }.getOrNull() }
            val projects = c.projects()
            val links = projects.associate { p -> p.id to runCatching { c.links(p.id) }.getOrDefault(emptyList()) }
            Triple(own, projects.map { p -> p to c.services(p.id).map { s -> s to runCatching { c.notes(s.id) }.getOrDefault(emptyList()) } }, links)
        }) { (own, data, links) ->
            showBanner(own, data.flatMap { it.second }.firstOrNull { it.first.id == own?.id }?.second.orEmpty())
            root.removeAllChildren()
            for ((p, services) in data) {
                val node = DefaultMutableTreeNode(p)
                for ((s, notes) in services) {
                    val serviceNode = DefaultMutableTreeNode(s)
                    notes.forEach { serviceNode.add(DefaultMutableTreeNode(NoteNode(s.id, it))) }
                    node.add(serviceNode)
                }
                val projectLinks = links[p.id].orEmpty()
                if (projectLinks.isNotEmpty()) {
                    val linksNode = DefaultMutableTreeNode(LinksNode(p.id, projectLinks))
                    projectLinks.forEach { linksNode.add(DefaultMutableTreeNode(LinkNode(it))) }
                    node.add(linksNode)
                }
                root.add(node)
            }
            treeModel.reload()
            // Раскрываются проекты, заметки сервисов остаются свёрнутыми
            for (i in 0 until root.childCount) tree.expandPath(TreePath(arrayOf(root, root.getChildAt(i))))
            // По умолчанию — сервис открытого проекта IDE
            select(selected ?: own?.let { Scope.service(it.id) } ?: data.firstOrNull()?.first?.let { Scope.project(it.id) })
        }
    }

    /** Открытый проект IDE не в базе знаний или ещё без заметок — подсказка с кнопкой (FR-10.2). */
    private fun showBanner(own: Service?, notes: List<dev.tribeknows.protocol.NoteInfo>) {
        when {
            own == null -> {
                bannerText.text = "Проект «${project.name}» ещё не в базе знаний: код не проиндексирован, заметок нет."
                bannerButton.text = "Инициализировать…"
                bannerAction = { AnalyzeDialog.initialize(project, scope) }
                banner.isVisible = true
            }
            notes.isEmpty() -> {
                bannerText.text = "Сервис «${own.name}» в базе знаний, но заметок об архитектуре, стиле и тестах ещё нет."
                bannerButton.text = "Запустить анализ…"
                bannerAction = { AnalyzeDialog.start(project, scope, own) }
                banner.isVisible = true
            }
            else -> banner.isVisible = false
        }
        banner.revalidate()
    }

    private fun select(target: Scope?) {
        if (target == null) {
            reloadSources()
            return
        }
        val nodes = root.depthFirstEnumeration().toList().filterIsInstance<DefaultMutableTreeNode>()
        val node = nodes.firstOrNull { n ->
            when (val o = n.userObject) {
                is TribeProject -> target.kind == ScopeKind.PROJECT && o.id == target.id
                is Service -> target.kind == ScopeKind.SERVICE && o.id == target.id
                else -> false
            }
        }
        if (node != null) tree.selectionPath = TreePath(node.path) else reloadSources()
    }

    /** Узел заметки относится к своему сервису: справа показываются документы сервиса. */
    private fun selectedNode(): Any? {
        val node = tree.lastSelectedPathComponent as? DefaultMutableTreeNode ?: return null
        val o = node.userObject
        return when (o) {
            is NoteNode -> (node.parent as? DefaultMutableTreeNode)?.userObject
            // Связи относятся к проекту: справа — его общие документы
            is LinksNode -> (node.parent as? DefaultMutableTreeNode)?.userObject
            is LinkNode -> ((node.parent as? DefaultMutableTreeNode)?.parent as? DefaultMutableTreeNode)?.userObject
            else -> o
        }
    }

    private fun selectedLinksNode(): Boolean = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject.let { it is LinksNode || it is LinkNode }

    private fun openLinks() {
        val p = selectedProject() ?: return
        LinksDialog(project, scope, p.id, p.name).show()
    }

    /** Сколько предложенных связей уже показано в уведомлении: повторно о тех же не сообщаем. */
    private val announcedLinks = HashMap<String, Int>()

    /** Новые найденные связи (FR-5.1): уведомление с переходом к проверке. */
    private fun linksChanged(projectId: String) {
        scope.coreThen(project, "TribeKnows: связи", { c -> c.projects().firstOrNull { it.id == projectId } to c.links(projectId) }) { (p, links) ->
            reloadTree()
            p ?: return@coreThen
            val proposed = links.count { it.status == LinkStatus.PROPOSED }
            val before = announcedLinks.put(projectId, proposed) ?: 0
            if (proposed <= before) return@coreThen
            val notification = com.intellij.notification.Notification(
                "TribeKnows", "Найдены связи между сервисами",
                "В проекте «${p.name}» ждут проверки: $proposed. Подтверждённые связи расширяют поиск по вопросам о сервисе.",
                com.intellij.notification.NotificationType.INFORMATION,
            )
            notification.addAction(com.intellij.notification.NotificationAction.createSimpleExpiring("Проверить связи") {
                LinksDialog(project, scope, p.id, p.name).show()
            })
            com.intellij.notification.Notifications.Bus.notify(notification, project)
        }
    }

    private fun selectedNote(): NoteNode? = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? NoteNode

    private fun openNote(n: NoteNode) {
        if (n.note.proposedPath != null) {
            NoteReview.show(project, scope, n.serviceId, n.note) { reloadTree() }
            return
        }
        val file = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath(n.note.path) ?: return
        com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).openFile(file, true)
    }

    private fun analysisFinished(r: dev.tribeknows.protocol.AnalysisResult) {
        reloadTree()
        val name = (0 until root.childCount).asSequence()
            .flatMap { i -> (root.getChildAt(i) as DefaultMutableTreeNode).children().asSequence() }
            .mapNotNull { (it as DefaultMutableTreeNode).userObject as? Service }
            .firstOrNull { it.id == r.serviceId }?.name ?: "сервис"
        val text = when {
            r.error != null -> "Анализ «$name» не выполнен: ${r.error}"
            else -> buildString {
                append("Анализ «$name» завершён. Заметок записано: ${r.written.size}.")
                if (r.proposed.isNotEmpty()) append(" Правленные вручную: ${r.proposed.joinToString()} — новые версии ждут сравнения в дереве «База знаний».")
                if (r.removedClaims > 0) append(" Удалено утверждений со ссылками на несуществующие файлы: ${r.removedClaims}.")
            }
        }
        val type = if (r.error != null) com.intellij.notification.NotificationType.WARNING else com.intellij.notification.NotificationType.INFORMATION
        val notification = com.intellij.notification.Notification("TribeKnows", "TribeKnows", text, type)
        if (r.error == null && r.written.isNotEmpty()) {
            notification.addAction(com.intellij.notification.NotificationAction.createSimpleExpiring("Открыть заметки") {
                scope.coreThen(project, "TribeKnows: заметки", { it.notes(r.serviceId) }) { notes ->
                    notes.firstOrNull { it.name == r.written.first() }?.let { openNote(NoteNode(r.serviceId, it)) }
                }
            })
        }
        com.intellij.notification.Notifications.Bus.notify(notification, project)
    }

    private fun selectedService(): Service? = selectedNode() as? Service

    /** Проект выбранного узла: ближайший предок-проект (для сервиса, заметки, связи). */
    private fun selectedProject(): TribeProject? {
        var node = tree.lastSelectedPathComponent as? DefaultMutableTreeNode
        while (node != null) {
            (node.userObject as? TribeProject)?.let { return it }
            node = node.parent as? DefaultMutableTreeNode
        }
        return null
    }

    private fun selectedScope(): Scope? = when (val o = selectedNode()) {
        is TribeProject -> Scope.project(o.id)
        is Service -> Scope.service(o.id)
        else -> null
    }

    private fun scopeLabel(): String = when (val o = selectedNode()) {
        is TribeProject -> "Общие документы проекта «${o.name}»"
        is Service -> "Документы сервиса «${o.name}» (проект «${selectedProject()?.name}»)"
        else -> ""
    }

    private fun createProject() {
        val name = Messages.showInputDialog(project, "Название проекта:", "Новый проект TribeKnows", null) ?: return
        if (name.isBlank()) return
        scope.coreThen(project, "TribeKnows: новый проект", { it.createProject(name) }) { p -> select(Scope.project(p.id)) }
    }

    private fun renameProject() {
        val p = selectedProject() ?: return
        val name = Messages.showInputDialog(project, "Новое название:", "Переименовать проект", null, p.name, null) ?: return
        if (name.isBlank() || name == p.name) return
        scope.core(project, "TribeKnows: переименование") { it.renameProject(p.id, name) }
    }

    private fun deleteSelected() {
        val service = selectedService()
        val p = selectedProject() ?: return
        val (title, text) = if (service != null) {
            "Удалить сервис" to "Удалить сервис «${service.name}» из базы знаний вместе с его индексом и загруженными документами?\n\nФайлы в папке ${service.rootPath} не изменятся."
        } else {
            "Удалить проект" to "Удалить проект «${p.name}» со всеми сервисами, индексами, загруженными документами и историей диалогов?\n\nФайлы в репозиториях не изменятся."
        }
        if (Messages.showYesNoDialog(project, text, title, "Удалить", "Отмена", Messages.getWarningIcon()) != Messages.YES) return
        scope.core(project, "TribeKnows: удаление") { c -> if (service != null) c.deleteService(service.id) else c.deleteProject(p.id) }
    }

    /** Сервис — папка репозитория или модули монорепозитория (FR-1.2, FR-1.3). */
    private fun addService() {
        val p = selectedProject()
        if (p == null) {
            Messages.showInfoMessage(project, "Сначала создайте проект или выберите его в дереве.", "Добавить сервис")
            return
        }
        val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor().withTitle("Папка сервиса или монорепозитория")
        val folder = FileChooser.chooseFile(descriptor, project, project.guessProjectDir()) ?: return
        scope.coreThen(project, "TribeKnows: добавление сервиса", { it.discover(folder.path) }) { found ->
            found.registered?.let {
                Messages.showInfoMessage(project, "Папка уже зарегистрирована как сервис «${it.name}».", "Добавить сервис")
                return@coreThen
            }
            val dialog = AddServiceDialog(found)
            if (!dialog.showAndGet()) return@coreThen
            val requests = dialog.selected().map { (name, path, kind) -> CreateServiceRequest(p.id, name, path, kind) }
            scope.coreThen(project, "TribeKnows: добавление сервиса", { c -> requests.map { c.createService(it) } }) { created ->
                created.lastOrNull()?.let { select(Scope.service(it.id)) }
            }
        }
    }

    /** Выбор: весь репозиторий одним сервисом или отдельные модули. */
    private inner class AddServiceDialog(private val found: DiscoverResponse) : DialogWrapper(project) {
        private val wholeRepo = JBCheckBox("Вся папка: ${found.suggestedName}", found.modules.isEmpty())
        private val moduleBoxes = found.modules.filter { it.registered == null }.map { JBCheckBox("Модуль ${it.name}  ${it.path}", true) to it }

        init {
            title = "Добавить сервис"
            init()
        }

        override fun createCenterPanel(): JComponent = JPanel(VerticalLayout(JBUI.scale(6))).apply {
            add(JBLabel("Папка: ${found.rootPath}"))
            add(wholeRepo)
            if (moduleBoxes.isNotEmpty()) {
                add(JBLabel("Найдены модули сборки — каждый можно добавить отдельным сервисом:").apply { border = JBUI.Borders.emptyTop(8) })
                moduleBoxes.forEach { add(it.first) }
            }
        }

        fun selected(): List<Triple<String, String, ServiceKind>> = buildList {
            if (wholeRepo.isSelected) add(Triple(found.suggestedName, found.rootPath, ServiceKind.REPOSITORY))
            moduleBoxes.filter { it.first.isSelected }.forEach { (_, m) -> add(Triple(m.name, m.path, ServiceKind.MODULE)) }
        }
    }

    // ---------- Документы ----------

    private fun reloadCode() {
        val service = selectedService()
        codeRow.isVisible = service != null
        if (service == null) return
        codeLabel.text = "Код: загрузка…"
        scope.coreThen(project, "TribeKnows: индекс кода", { it.codeInfo(service.id) }) { info ->
            if (selectedService()?.id == service.id) showCode(info)
        }
    }

    private fun showCode(info: CodeIndexInfo) {
        codeLabel.text = if (info.files == 0) "Код ещё не проиндексирован"
        else buildString {
            append("Код: ${info.files} файлов, ${info.chunks} фрагментов")
            if (info.parseErrors > 0) append(", разобраны по строкам: ${info.parseErrors}")
            info.lastIndexedAt?.let { append(" · обновлён ").append(DATE.format(Date(it))) }
        }
        codeLabel.toolTipText = info.byKind.entries.sortedByDescending { it.value }.joinToString("<br>", "<html>", "</html>") { "${it.key.name.lowercase()}: ${it.value}" }
    }

    private fun showCodeJob(job: Job) {
        if (job.state == JobState.RUNNING) codeLabel.text = "Код: индексация ${job.done} из ${job.total}…"
        else if (job.state == JobState.FAILED) codeLabel.text = "Код: ошибка индексации — ${job.current.orEmpty()}"
    }

    private fun reindexCode() {
        val service = selectedService() ?: return
        scope.core(project, "TribeKnows: индекс кода") { it.reindexCode(service.id) }
    }

    private fun reloadSources() {
        val target = selectedScope()
        scopeTitle.text = scopeLabel()
        reloadCode()
        if (target == null) {
            allSources = emptyList()
            applyFilter()
            return
        }
        scope.coreThen(project, "TribeKnows: документы", { it.sources(target) }) { list ->
            if (selectedScope() == target) {
                allSources = list
                applyFilter()
            }
        }
    }

    private fun applyFilter() {
        val wanted = when (statusFilter.selectedIndex) {
            1 -> setOf(SourceStatus.READY)
            2 -> setOf(SourceStatus.QUEUED, SourceStatus.INDEXING)
            3 -> setOf(SourceStatus.FAILED)
            else -> null
        }
        val selectedIds = selectedSources().map { it.id }.toSet()
        sourcesModel.items = allSources.filter { wanted == null || it.status in wanted }
        sourcesModel.items.forEachIndexed { i, s -> if (s.id in selectedIds) sourcesTable.addRowSelectionInterval(i, i) }
        sourcesTable.emptyText.text = if (selectedScope() == null) "Выберите проект или сервис слева" else "Документов нет — перетащите файлы сюда"
    }

    private fun selectedSources(): List<Source> = sourcesTable.selectedRows.map { sourcesModel.getItem(sourcesTable.convertRowIndexToModel(it)) }

    private fun chooseAndUpload() {
        val target = selectedScope() ?: return
        val descriptor = FileChooserDescriptorFactory.createAllButJarContentsDescriptor().withTitle("Документы для базы знаний")
        val files = FileChooser.chooseFiles(descriptor, project, null)
        if (files.isNotEmpty()) upload(project, scope, target, files.map { it.path })
    }

    private fun openSelected() {
        val s = selectedSources().singleOrNull() ?: return
        SourceOpener.open(project, dev.tribeknows.protocol.SourceLink(dev.tribeknows.protocol.SourceKind.DOCUMENT, s.id, s.storedPath, s.fileName))
    }

    private fun reindexSelected() {
        val ids = selectedSources().map { it.id }
        scope.core(project, "TribeKnows: переиндексация") { c -> ids.forEach { c.reindexSource(it) } }
    }

    private fun deleteSources() {
        val list = selectedSources()
        if (list.isEmpty()) return
        val text = if (list.size == 1) "Удалить «${list.single().fileName}» из базы знаний?" else "Удалить документов из базы знаний: ${list.size}?"
        if (Messages.showYesNoDialog(project, "$text\n\nИсходные файлы не изменятся.", "Удалить документы", "Удалить", "Отмена", null) != Messages.YES) return
        scope.core(project, "TribeKnows: удаление") { c -> list.forEach { c.deleteSource(it.id) } }
    }

    /** Перенос в другую область (FR-2.2). */
    private fun moveSelected() {
        val list = selectedSources()
        if (list.isEmpty()) return
        val current = selectedScope()
        scope.coreThen(project, "TribeKnows: перенос", { ScopeItem.all(it).filter { item -> item.scope != current } }) { items ->
            if (items.isEmpty()) return@coreThen
            val step = object : BaseListPopupStep<ScopeItem>("Перенести в", items) {
                override fun getTextFor(value: ScopeItem) = value.label
                override fun onChosen(selectedValue: ScopeItem, finalChoice: Boolean): PopupStep<*>? {
                    doFinalStep {
                        scope.core(project, "TribeKnows: перенос") { c -> list.forEach { c.moveSource(it.id, selectedValue.scope!!) } }
                    }
                    return FINAL_CHOICE
                }
            }
            JBPopupFactory.getInstance().createListPopup(step).showInFocusCenter()
        }
    }

    private fun installDrop(component: JComponent) {
        component.transferHandler = object : TransferHandler() {
            override fun canImport(support: TransferSupport) = support.isDataFlavorSupported(DataFlavor.javaFileListFlavor)

            override fun importData(support: TransferSupport): Boolean {
                val target = selectedScope()
                if (target == null) {
                    notifyError(project, "TribeKnows", "Выберите проект или сервис, в который загрузить документы")
                    return false
                }
                @Suppress("UNCHECKED_CAST")
                val files = runCatching { support.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<File> }.getOrNull() ?: return false
                upload(project, scope, target, files.map { it.absolutePath })
                return true
            }
        }
    }

    override fun dispose() {
        reloadTimer.stop()
    }

    companion object {
        private val DATE = SimpleDateFormat("dd.MM.yyyy HH:mm")

        fun statusText(s: SourceStatus) = when (s) {
            SourceStatus.QUEUED -> "в очереди"
            SourceStatus.INDEXING -> "индексируется"
            SourceStatus.READY -> "готов"
            SourceStatus.FAILED -> "ошибка"
        }

        /** Загрузка файлов в область с итоговым уведомлением: что принято, что пропущено и почему. */
        fun upload(project: Project, scope: CoroutineScope, target: Scope, paths: List<String>) {
            scope.coreThen(project, "TribeKnows: загрузка", { c: CoreClient -> c.addSources(target, paths) }) { r: AddSourcesResponse ->
                val parts = buildList {
                    if (r.queued.isNotEmpty()) add("В очереди: ${r.queued.size}. Ход загрузки — на вкладке «Индексация».")
                    if (r.duplicates.isNotEmpty()) add("Уже загружены: ${r.duplicates.size}")
                    r.rejected.forEach { add("${File(it.path).name}: ${it.reason}") }
                }
                if (r.rejected.isNotEmpty() && r.queued.isEmpty()) notifyError(project, "TribeKnows: файлы не приняты", parts.joinToString("\n"))
                else notifyInfo(project, "TribeKnows: загрузка документов", parts.joinToString("\n").ifEmpty { "Нет файлов для загрузки" })
            }
        }

        private fun column(name: String, value: (Source) -> String) = object : ColumnInfo<Source, String>(name) {
            override fun valueOf(item: Source): String = value(item)
        }

        /** Флажок в меню: [state] `null` — пункт скрыт. */
        private fun toggle(text: String, state: () -> Boolean?, set: (Boolean) -> Unit) = object : com.intellij.openapi.actionSystem.ToggleAction(text) {
            override fun isSelected(e: AnActionEvent) = state() == true
            override fun setSelected(e: AnActionEvent, value: Boolean) = set(value)
            override fun update(e: AnActionEvent) {
                super.update(e)
                e.presentation.isEnabledAndVisible = state() != null
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }

        private fun action(text: String, icon: javax.swing.Icon, enabled: () -> Boolean = { true }, run: () -> Unit) =
            object : AnAction(text, null, icon) {
                override fun actionPerformed(e: AnActionEvent) = run()
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = enabled()
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            }
    }
}

/** Заметка сервиса в дереве. */
private data class LinksNode(val projectId: String, val links: List<dev.tribeknows.protocol.ServiceLink>)

private data class LinkNode(val link: dev.tribeknows.protocol.ServiceLink)

private data class NoteNode(val serviceId: String, val note: dev.tribeknows.protocol.NoteInfo)
