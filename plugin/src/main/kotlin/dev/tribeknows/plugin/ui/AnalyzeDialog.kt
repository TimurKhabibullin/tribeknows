package dev.tribeknows.plugin.ui

import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.tribeknows.plugin.core.CoreClient
import dev.tribeknows.protocol.AnalysisEstimate
import dev.tribeknows.protocol.CreateServiceRequest
import dev.tribeknows.protocol.Project as TribeProject
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.ServiceKind
import dev.tribeknows.protocol.ServiceNotes
import kotlinx.coroutines.CoroutineScope
import java.awt.BorderLayout
import java.awt.GridLayout
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Анализ сервиса (FR-3.7, FR-10.2): оценка объёма, модель, предупреждение об отправке кода в облако,
 * выбор заметок и настройка «Хранить заметки в git». Запуск — только после подтверждения.
 */
class AnalyzeDialog(
    private val project: Project,
    private val service: Service,
    private val estimate: AnalysisEstimate,
) : DialogWrapper(project) {
    private val noteBoxes = ServiceNotes.ALL.associateWith { name ->
        JBCheckBox(ServiceNotes.title(name) + "  ($name.md)" + if (name in estimate.editedNotes) " — правлена вручную, новая версия придёт на сравнение" else "", true)
    }
    private val keepInGit = JBCheckBox("Хранить заметки в git (иначе папка .tribe исключается через .git/info/exclude)", service.keepNotesInGit)

    val selectedNotes: List<String> get() = noteBoxes.filterValues { it.isSelected }.keys.toList()
    val keepNotesInGit: Boolean get() = keepInGit.isSelected

    init {
        title = "Анализ сервиса «${service.name}»"
        setOKButtonText("Запустить анализ")
        isOKActionEnabled = estimate.blockedReason == null
        init()
    }

    override fun createCenterPanel(): JComponent = JPanel(VerticalLayout(JBUI.scale(8))).apply {
        add(JBLabel(html("Ядро просмотрит код сервиса, составит сводки по его частям и напишет заметки в <code>.tribe/</code>: " +
            "архитектура, принятые подходы, стиль, библиотеки, доменная модель, тесты, интеграции. " +
            "Каждое утверждение — со ссылкой на файл; ссылки на несуществующие файлы удаляются.")))
        val e = estimate
        add(JBLabel(html("<b>Объём:</b> ${e.files} файлов, ${e.lines} строк, пакетов: ${e.packages}.<br>" +
            "<b>Запросов к модели:</b> ${e.llmCalls}, примерно ${thousands(e.inputTokens)} токенов на входе и ${thousands(e.outputTokens)} на выходе.")))
        add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            add(JBLabel(html("<b>Модель анализа:</b> ${e.model ?: "не выбрана"}")), BorderLayout.WEST)
            add(ActionLink("Изменить в настройках") {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, "TribeKnows")
            }, BorderLayout.CENTER)
        })
        if (e.cloud) {
            add(JBLabel(html("<b>Код сервиса будет отправлен облачному провайдеру</b> (${e.model}): шапки классов, " +
                "образцы файлов целиком, файлы сборки и конфигурации. Пароли и ключи в конфигурации заменяются на ***.")).apply {
                foreground = JBColor.ORANGE
            })
        } else if (e.model != null) {
            add(JBLabel("Модель локальная: код не покидает компьютер. На локальной модели анализ может занять несколько минут.").apply {
                foreground = UIUtil.getContextHelpForeground()
            })
        }
        e.blockedReason?.let { add(JBLabel(html("<b>Запуск невозможен:</b> $it")).apply { foreground = JBColor.RED }) }
        add(JBLabel("Заметки:"))
        add(JPanel(GridLayout(0, 1)).apply { noteBoxes.values.forEach { add(it) } })
        add(keepInGit)
    }

    override fun doValidate() = if (selectedNotes.isEmpty()) com.intellij.openapi.ui.ValidationInfo("Выберите хотя бы одну заметку") else null

    private fun thousands(n: Int) = if (n >= 1000) "${(n + 500) / 1000} тыс." else n.toString()

    companion object {
        /** Оценка, диалог и запуск. */
        fun start(project: Project, scope: CoroutineScope, service: Service) {
            scope.coreThen(project, "TribeKnows: анализ сервиса", { it.estimateAnalysis(service.id) }) { estimate ->
                val dialog = AnalyzeDialog(project, service, estimate)
                if (!dialog.showAndGet()) return@coreThen
                val notes = dialog.selectedNotes
                val keep = dialog.keepNotesInGit
                scope.coreThen(project, "TribeKnows: анализ сервиса", { c: CoreClient ->
                    if (keep != service.keepNotesInGit) c.setKeepNotesInGit(service.id, keep)
                    c.analyze(service.id, notes)
                }) {
                    notifyInfo(project, "TribeKnows", "Анализ сервиса «${service.name}» запущен. Ход — на вкладке «Индексация».")
                }
            }
        }

        /**
         * Мастер инициализации (FR-10.2): сервис открытого проекта; если он ещё не зарегистрирован —
         * сначала регистрация (проект базы знаний и имя), затем анализ.
         */
        fun initialize(project: Project, scope: CoroutineScope) {
            val root = project.guessProjectDir()?.path ?: return
            scope.coreThen(project, "TribeKnows: инициализация", { c -> Triple(c.resolveService(root), c.projects(), c.discover(root)) }) { (service, projects, found) ->
                if (service != null) {
                    start(project, scope, service)
                    return@coreThen
                }
                val dialog = RegisterDialog(project, root, found.suggestedName, projects)
                if (!dialog.showAndGet()) return@coreThen
                scope.coreThen(project, "TribeKnows: инициализация", { c: CoreClient ->
                    val projectId = dialog.existingProject?.id ?: c.createProject(dialog.newProjectName).id
                    c.createService(CreateServiceRequest(projectId, dialog.serviceName, root, ServiceKind.REPOSITORY))
                }) { created -> start(project, scope, created) }
            }
        }
    }

    /** Регистрация папки проекта IDE как сервиса базы знаний. */
    private class RegisterDialog(project: Project, private val root: String, suggested: String, projects: List<TribeProject>) : DialogWrapper(project) {
        private val NEW = "Новый проект…"
        private val projectBox = ComboBox((projects.map { it.name } + NEW).toTypedArray())
        private val newProjectField = JBTextField(suggested.substringBefore('-').ifEmpty { suggested })
        private val nameField = JBTextField(suggested)
        private val byName = projects.associateBy { it.name }

        val existingProject: TribeProject? get() = byName[projectBox.selectedItem as String]
        val newProjectName: String get() = newProjectField.text.trim()
        val serviceName: String get() = nameField.text.trim()

        init {
            title = "Инициализация TribeKnows"
            setOKButtonText("Далее")
            projectBox.addActionListener { newProjectField.isEnabled = existingProject == null }
            newProjectField.isEnabled = existingProject == null
            init()
        }

        override fun createCenterPanel(): JComponent = JPanel(VerticalLayout(JBUI.scale(6))).apply {
            add(JBLabel(html("Папка <code>$root</code> ещё не зарегистрирована. Сервис — это репозиторий или модуль; " +
                "сервисы объединяются в проект базы знаний с общими документами.")))
            add(JBLabel("Проект базы знаний:"))
            add(projectBox)
            add(JBLabel("Имя нового проекта:"))
            add(newProjectField)
            add(JBLabel("Имя сервиса:"))
            add(nameField)
        }

        override fun doValidate(): com.intellij.openapi.ui.ValidationInfo? = when {
            serviceName.isEmpty() -> com.intellij.openapi.ui.ValidationInfo("Укажите имя сервиса", nameField)
            existingProject == null && newProjectName.isEmpty() -> com.intellij.openapi.ui.ValidationInfo("Укажите имя проекта", newProjectField)
            else -> null
        }
    }
}

/** HTML-подпись с переносом строк по ширине диалога. */
private fun html(body: String) = "<html><body style='width: ${JBUI.scale(480)}px'>$body</body></html>"

/** Решение по новой версии заметки, правленной вручную (FR-3.5): diff, принять или оставить свою. */
object NoteReview {
    fun show(project: Project, scope: CoroutineScope, serviceId: String, note: dev.tribeknows.protocol.NoteInfo, onDone: () -> Unit = {}) {
        val proposed = note.proposedPath ?: return
        val fs = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
        val current = fs.refreshAndFindFileByPath(note.path)
        val next = fs.refreshAndFindFileByPath(proposed) ?: return
        val factory = com.intellij.diff.DiffContentFactory.getInstance()
        val request = com.intellij.diff.requests.SimpleDiffRequest(
            "Заметка ${note.name}.md: ваша версия и новая от анализа",
            if (current != null) factory.create(project, current) else factory.createEmpty(),
            factory.create(project, next),
            "Сейчас (с ручными правками)",
            "Новая версия",
        )
        com.intellij.diff.DiffManager.getInstance().showDiff(project, request)
        val choice = Messages.showYesNoCancelDialog(
            project,
            "Заменить заметку ${note.name}.md новой версией? Ручные правки при этом пропадут — перенесите нужное в новую версию заранее.",
            "Новая версия заметки",
            "Принять новую",
            "Оставить мою",
            "Решить позже",
            null,
        )
        when (choice) {
            Messages.YES -> scope.coreThen(project, "TribeKnows: заметка", { it.acceptNote(serviceId, note.name) }) { refresh(note.path); onDone() }
            Messages.NO -> scope.coreThen(project, "TribeKnows: заметка", { it.rejectNote(serviceId, note.name) }) { onDone() }
        }
    }

    fun refresh(path: String) {
        com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByPath(path)?.refresh(true, false)
    }
}
