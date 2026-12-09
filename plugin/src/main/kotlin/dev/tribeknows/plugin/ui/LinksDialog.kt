package dev.tribeknows.plugin.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.TableView
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListTableModel
import com.intellij.util.ui.UIUtil
import dev.tribeknows.protocol.CreateLinkRequest
import dev.tribeknows.protocol.LinkKind
import dev.tribeknows.protocol.LinkStatus
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.ServiceLink
import dev.tribeknows.protocol.UpdateLinkRequest
import kotlinx.coroutines.CoroutineScope
import java.awt.BorderLayout
import java.awt.Dimension
import java.nio.file.Path
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel

/**
 * Связи между сервисами проекта (FR-5.1, FR-5.2): найденные в коде предлагаются, пользователь
 * подтверждает, отклоняет, правит или добавляет свои. Подтверждённые записываются в `service.yaml`.
 */
class LinksDialog(
    private val project: Project,
    private val scope: CoroutineScope,
    private val projectId: String,
    projectName: String,
) : DialogWrapper(project, false) {
    private var services: List<Service> = emptyList()
    private var loaded = false

    private val model = ListTableModel<ServiceLink>(
        column("Откуда") { it.fromName },
        column("Куда") { it.toName },
        column("Вид") { it.kind.title() },
        // Описание может прийти из service.yaml чужого репозитория: строка с <html> не должна стать разметкой
        column("Что связывает") { it.detail.let { d -> if (d.trimStart().startsWith("<html", ignoreCase = true)) " $d" else d } },
        column("Статус") { status(it) },
    )
    private val table = TableView(model).apply {
        setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
        emptyText.text = "Связей пока нет"
        emptyText.appendSecondaryText("Найти в коде", com.intellij.ui.SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { discover() }
    }
    private val evidence = JBLabel().apply {
        foreground = UIUtil.getContextHelpForeground()
        border = JBUI.Borders.empty(6, 2)
        verticalAlignment = JBLabel.TOP
    }

    init {
        title = "Связи между сервисами — $projectName"
        setOKButtonText("Закрыть")
        init()
        table.selectionModel.addListSelectionListener { showEvidence() }
        table.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                if (e.clickCount == 2) openEvidence()
            }
        })
        reload()
    }

    override fun createActions(): Array<Action> = arrayOf(okAction)

    override fun createCenterPanel(): JComponent {
        val toolbar = ActionManager.getInstance().createActionToolbar("TribeLinks", DefaultActionGroup(
            action("Подтвердить", AllIcons.Actions.Checked, { selected().isNotEmpty() }) { setStatus(LinkStatus.CONFIRMED) },
            action("Отклонить: связь не настоящая", AllIcons.Actions.Cancel, { selected().isNotEmpty() }) { setStatus(LinkStatus.REJECTED) },
            action("Добавить связь…", AllIcons.General.Add) { edit(null) },
            action("Изменить…", AllIcons.Actions.Edit, { selected().size == 1 }) { selected().singleOrNull()?.let { edit(it) } },
            action("Удалить", AllIcons.General.Remove, { selected().isNotEmpty() }) { deleteSelected() },
            action("Найти в коде заново", AllIcons.Actions.Refresh) { discover() },
        ), true).apply { targetComponent = table }
        val hint = JBLabel(
            "<html>Связи найдены в коде и конфигурации: Feign, WebClient и RestClient, адреса вида http://имя-сервиса, Kafka, RabbitMQ, gRPC, OpenAPI, общие библиотеки. " +
                "Вопрос о сервисе ищет ответ и в связанных с ним: в подтверждённых — с большим весом, отклонённые не учитываются. " +
                "Подтверждённые связи сохраняются в <code>.tribe/service.yaml</code> сервиса, от которого идёт связь.</html>",
        ).apply { foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.emptyBottom(6) }
        return JPanel(BorderLayout()).apply {
            preferredSize = Dimension(JBUI.scale(820), JBUI.scale(440))
            add(JPanel(BorderLayout()).apply { add(hint, BorderLayout.NORTH); add(toolbar.component, BorderLayout.SOUTH) }, BorderLayout.NORTH)
            add(JBScrollPane(table), BorderLayout.CENTER)
            add(evidence, BorderLayout.SOUTH)
        }
    }

    private fun selected(): List<ServiceLink> = table.selectedObjects.toList()

    private fun reload(then: () -> Unit = {}) {
        // Первая загрузка идёт из init, когда диалог ещё не показан и модальность вызывающего места —
        // немодальная: такой ответ ждал бы закрытия диалога. Обработчик трогает только сам диалог,
        // поэтому доставляется при любой модальности
        scope.coreThen(project, "TribeKnows: связи", { c -> c.services(projectId) to c.links(projectId) }, ModalityState.any()) { (s, links) ->
            services = s
            loaded = true
            show(links)
            then()
        }
    }

    private fun show(links: List<ServiceLink>) {
        val ids = selected().map { it.id }.toSet()
        model.items = links
        links.withIndex().filter { it.value.id in ids }.forEach { table.selectionModel.addSelectionInterval(it.index, it.index) }
        showEvidence()
    }

    private fun discover() {
        scope.coreThen(project, "TribeKnows: поиск связей", { it.discoverLinks(projectId) }, ModalityState.any()) { show(it) }
    }

    private fun setStatus(status: LinkStatus) {
        val ids = selected().map { it.id }
        scope.coreThen(project, "TribeKnows: связи", { c -> ids.forEach { c.updateLink(it, UpdateLinkRequest(status = status)) } }) { reload() }
    }

    private fun deleteSelected() {
        val links = selected()
        val text = "Удалить связей: ${links.size}?\n\nНайденные в коде связи при следующем поиске появятся снова как предложенные. " +
            "Чтобы связь больше не предлагалась, её лучше отклонить."
        if (Messages.showYesNoDialog(project, text, "Удалить связи", "Удалить", "Отмена", Messages.getWarningIcon()) != Messages.YES) return
        scope.coreThen(project, "TribeKnows: связи", { c -> links.forEach { c.deleteLink(it.id) } }) { reload() }
    }

    private fun edit(link: ServiceLink?) {
        if (!loaded) return
        if (services.size < 2) {
            Messages.showInfoMessage(project, "В проекте меньше двух сервисов: связывать нечего.", "Связи")
            return
        }
        val form = LinkForm(services, link)
        if (!form.showAndGet()) return
        val from = form.from.item ?: return
        val to = form.to.item ?: return
        val kind = form.kind.item ?: LinkKind.OTHER
        val detail = form.detail.text.trim()
        scope.coreThen(project, "TribeKnows: связи", { c ->
            if (link == null) c.createLink(CreateLinkRequest(from.id, to.id, kind, detail))
            else c.updateLink(link.id, UpdateLinkRequest(status = LinkStatus.CONFIRMED, kind = kind, detail = detail))
        }) { reload() }
    }

    private fun showEvidence() {
        val link = selected().singleOrNull()
        evidence.text = when {
            link == null -> " "
            link.evidence.isEmpty() -> "Связь добавлена вручную."
            else -> "<html>Где найдено (двойной щелчок открывает первое место):<br>" + link.evidence.joinToString("<br>") { e ->
                val service = services.firstOrNull { it.id == e.serviceId }?.name ?: "?"
                "$service: <b>${esc(e.path)}:${e.line}</b> &nbsp;<code>${esc(e.text.take(120))}</code>"
            } + "</html>"
        }
    }

    private fun openEvidence() {
        val e = selected().singleOrNull()?.evidence?.firstOrNull() ?: return
        val root = services.firstOrNull { it.id == e.serviceId }?.rootPath ?: return
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(root).resolve(e.path)) ?: return
        OpenFileDescriptor(project, file, (e.line - 1).coerceAtLeast(0), 0).navigate(true)
    }

    /** Форма связи: для найденной в коде меняются только вид и подробности. */
    private inner class LinkForm(services: List<Service>, link: ServiceLink?) : DialogWrapper(project) {
        val from = ComboBox(services.toTypedArray()).apply { renderer = com.intellij.ui.SimpleListCellRenderer.create("") { it.name } }
        val to = ComboBox(services.toTypedArray()).apply { renderer = com.intellij.ui.SimpleListCellRenderer.create("") { it.name } }
        val kind = ComboBox(LinkKind.entries.toTypedArray()).apply { renderer = com.intellij.ui.SimpleListCellRenderer.create("") { it.title() } }
        val detail = JBTextField()

        init {
            title = if (link == null) "Новая связь" else "Изменить связь"
            if (link != null) {
                from.item = services.firstOrNull { it.id == link.fromServiceId }
                to.item = services.firstOrNull { it.id == link.toServiceId }
                from.isEnabled = false
                to.isEnabled = false
                kind.item = link.kind
                detail.text = link.detail
            } else {
                to.selectedIndex = 1
                kind.item = LinkKind.HTTP
            }
            init()
        }

        override fun doValidate() = when {
            from.item?.id == to.item?.id -> com.intellij.openapi.ui.ValidationInfo("Сервис не может быть связан сам с собой", to)
            else -> null
        }

        override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
            .addLabeledComponent("Сервис, который использует:", from)
            .addLabeledComponent("Сервис, который используется:", to)
            .addLabeledComponent("Вид связи:", kind)
            .addLabeledComponent("Что связывает:", detail)
            .addComponentToRightColumn(JBLabel("Имя в адресе, топик, очередь, gRPC-сервис или артефакт").apply { foreground = UIUtil.getContextHelpForeground() })
            .panel.apply { preferredSize = Dimension(JBUI.scale(460), preferredSize.height) }
    }

    companion object {
        fun status(l: ServiceLink) = when (l.status) {
            LinkStatus.PROPOSED -> "предложена"
            LinkStatus.CONFIRMED -> if (l.manual) "добавлена вручную" else "подтверждена"
            LinkStatus.REJECTED -> "отклонена"
        }

        private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

        private fun column(name: String, value: (ServiceLink) -> String) = object : ColumnInfo<ServiceLink, String>(name) {
            override fun valueOf(item: ServiceLink): String = value(item)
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
