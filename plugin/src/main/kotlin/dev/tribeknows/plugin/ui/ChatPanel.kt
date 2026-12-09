package dev.tribeknows.plugin.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.tribeknows.plugin.TribeBundle
import dev.tribeknows.plugin.core.TribeCoreService
import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.IdeContext
import dev.tribeknows.plugin.core.IdeContexts
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.Citation
import dev.tribeknows.protocol.CoreEvent
import dev.tribeknows.protocol.ScopeKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.JButton
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.HyperlinkEvent

/**
 * Чат. С выбранной областью ответ строится по базе знаний со ссылками на источники,
 * без неё — обычный диалог с моделью.
 */
class ChatPanel(
    private val project: Project,
    private val scope: CoroutineScope,
    parent: Disposable,
) : JPanel(BorderLayout()), Disposable {
    private val messagesPanel = WidthTrackingPanel(VerticalLayout(JBUI.scale(10))).apply { border = JBUI.Borders.empty(8) }
    private val scroll = JBScrollPane(messagesPanel, JBScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER).apply { border = JBUI.Borders.empty() }
    private val scopeBox = ComboBox<ScopeItem>().apply { renderer = com.intellij.ui.SimpleListCellRenderer.create("") { it.label } }.shrinkable(60)
    private val statusLabel = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }.shrinkable()
    private val input = JBTextArea(3, 0).apply {
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty(6)
        emptyText.text = TribeBundle.message("chat.placeholder")
    }
    private val sendButton = JButton(TribeBundle.message("chat.send"))
    private val stopButton = JButton(TribeBundle.message("chat.stop")).apply { isEnabled = false }
    private val newChatButton = JButton(AllIcons.General.Add).apply { toolTipText = "Новый диалог" }
    private val historyButton = JButton(AllIcons.Vcs.History).apply { toolTipText = "История диалогов" }
    /** Контекст из редактора в запросе (FR-6.4). */
    private val contextBox = com.intellij.ui.components.JBCheckBox("Открытый файл", true).apply {
        toolTipText = "Добавлять к вопросу открытый файл, выделенный код и метод под курсором"
    }

    private val history = mutableListOf<ChatMessage>()
    private var chatId: String? = null
    private var running: Job? = null
    private var loadingScopes = false

    init {
        Disposer.register(parent, this)
        shrinkable(PANEL_MIN_WIDTH)
        val top = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(4))
            add(JBLabel("Область: "), BorderLayout.WEST)
            add(scopeBox, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 2, 0)).apply { add(newChatButton); add(historyButton) }, BorderLayout.EAST)
        }
        add(top, BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)

        val buttons = JPanel(VerticalLayout(JBUI.scale(4))).apply {
            border = JBUI.Borders.empty(4)
            add(sendButton)
            add(stopButton)
        }
        val bottom = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.customLineTop(JBColor.border())
            add(JPanel(BorderLayout()).apply {
                add(statusLabel.apply { border = JBUI.Borders.empty(2, 8) }, BorderLayout.CENTER)
                add(contextBox.apply { border = JBUI.Borders.empty(0, 4) }, BorderLayout.EAST)
            }.shrinkable(), BorderLayout.NORTH)
            add(JBScrollPane(input), BorderLayout.CENTER)
            add(buttons, BorderLayout.EAST)
        }
        add(bottom, BorderLayout.SOUTH)

        sendButton.addActionListener { send() }
        stopButton.addActionListener { running?.cancel() }
        newChatButton.addActionListener { newChat() }
        historyButton.addActionListener { showHistory() }
        scopeBox.addActionListener {
            if (loadingScopes) return@addActionListener
            (scopeBox.selectedItem as? ScopeItem)?.let { remember(it) }
            newChat()
        }
        input.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER && !e.isShiftDown) {
                    e.consume()
                    send()
                } else if (e.keyCode == KeyEvent.VK_ENTER) {
                    e.consume()
                    input.insert("\n", input.caretPosition)
                }
            }
        })

        ChatLauncher.register(project, this)
        showHint()
        reloadScopes()
        scope.launch {
            TribeCoreService.getInstance().events.collect { e ->
                if (e is CoreEvent.RegistryChanged || e is CoreEvent.LinksChanged) withContext(Dispatchers.EDT) { reloadScopes() }
            }
        }
    }

    // ---------- Области ----------

    private fun scopeKey() = "tribeknows.chat.scope"

    private fun remember(item: ScopeItem) {
        PropertiesComponent.getInstance(project).setValue(scopeKey(), item.key())
    }

    /** Сервис открытого проекта IDE в реестре; `null` — проект ещё не добавлен в базу знаний. */
    private var projectService: dev.tribeknows.protocol.Service? = null
    private var scopesLoaded = false

    /**
     * Область по умолчанию (FR-1.4): выбранная пользователем вручную; иначе сервис открытого файла или проекта IDE;
     * иначе без базы знаний. Чужой проект из реестра сам не подставляется.
     */
    private fun reloadScopes() {
        val filePath = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()?.path
        val projectPath = project.guessProjectDir()?.path
        scope.coreThen(project, "TribeKnows: области", { c ->
            val items = listOf(ScopeItem.NONE) + ScopeItem.forChat(c)
            fun resolve(path: String?) = path?.let { runCatching { c.resolveService(it) }.getOrNull() }
            Triple(items, resolve(filePath) ?: resolve(projectPath), resolve(projectPath))
        }) { (items, resolved, ofProject) ->
            projectService = ofProject
            val saved = PropertiesComponent.getInstance(project).getValue(scopeKey())
            val byFile = items.firstOrNull { resolved != null && it.scope?.kind == ScopeKind.SERVICE && it.scope.id == resolved.id && !it.serviceOnly }
            val pick = if (saved != null) {
                items.firstOrNull { it.key() == saved } ?: items.firstOrNull { it.scope?.toString() == saved.removeSuffix(":only") } ?: byFile ?: ScopeItem.NONE
            } else byFile ?: ScopeItem.NONE
            loadingScopes = true
            try {
                scopeBox.removeAllItems()
                items.forEach { scopeBox.addItem(it) }
                scopeBox.selectedItem = pick
            } finally {
                loadingScopes = false
            }
            scopesLoaded = true
            // Подсказка зависит от области: перерисовываем, пока диалог пуст
            if (history.isEmpty() && running == null) {
                messagesPanel.removeAll()
                showHint()
                messagesPanel.revalidate()
                messagesPanel.repaint()
            }
        }
    }

    private fun selectedScope(): ScopeItem = scopeBox.selectedItem as? ScopeItem ?: ScopeItem.NONE

    // ---------- Диалог ----------

    private fun newChat() {
        if (running != null) return
        history.clear()
        chatId = null
        messagesPanel.removeAll()
        showHint()
        statusLabel.text = ""
        messagesPanel.revalidate()
        messagesPanel.repaint()
    }

    private fun showHint() {
        if (!scopesLoaded) return
        val item = selectedScope()
        val text = when {
            item.scope != null -> "Ответ будет построен по документам, коду и заметкам области «${item.label}» со ссылками на источники."
            projectService == null -> "<html>Проект «${project.name}» ещё не добавлен в базу знаний TribeKnows, поэтому вопрос уйдёт модели без поиска. " +
                "Чтобы ответы строились по коду и документам этого проекта, инициализируйте его.</html>"
            else -> "Вопрос уйдёт модели без поиска по базе знаний."
        }
        messagesPanel.add(JBLabel(text).apply { foreground = UIUtil.getContextHelpForeground() })
        if (item.scope == null && projectService == null) {
            messagesPanel.add(com.intellij.ui.components.ActionLink("Инициализировать проект в TribeKnows…") {
                AnalyzeDialog.initialize(project, scope)
            })
        }
    }

    private fun send() {
        val question = input.text.trim()
        if (question.isEmpty() || running != null) return
        input.text = ""
        ask(question, if (contextBox.isSelected) IdeContexts.current(project) else null)
    }

    /** Вопрос из поля ввода или из действия в редакторе. */
    fun ask(question: String, ide: IdeContext?) {
        if (running != null) {
            notifyInfo(project, "TribeKnows", "Дождитесь окончания текущего ответа")
            return
        }
        if (history.isEmpty()) messagesPanel.removeAll()
        history += ChatMessage(ChatRole.USER, question)
        val shown = question + (ide?.let { c ->
            val lines = when {
                c.selection == null -> ""
                c.autoSelected && c.selectionStartLine == 1 -> ", весь файл"
                else -> c.selectionStartLine?.let { a -> ", строки $a–${c.selectionEndLine ?: a}" }.orEmpty()
            }
            "\n\n_Контекст: `${c.displayPath}`${c.symbol?.let { " › $it" }.orEmpty()}${lines}_"
        }.orEmpty())
        addMessage(ChatRole.USER).setMarkdown(shown, emptyList())
        val answerView = addMessage(ChatRole.ASSISTANT)
        setBusy(true)

        val item = selectedScope()
        // Пользователь не выбирал область сам — берётся сервис открытого файла (FR-1.4)
        val manual = PropertiesComponent.getInstance(project).getValue(scopeKey()) != null
        val answer = StringBuilder()
        statusLabel.text = if (item.scope != null) "Поиск по базе знаний…" else "Ожидание ответа модели…"
        running = scope.launch {
            var failure: String? = null
            var stopped = false
            var citations: List<Citation> = emptyList()
            var invalid: List<Int> = emptyList()
            try {
                val service = TribeCoreService.getInstance()
                val client = service.client()
                var target = item
                if (!manual && ide != null) {
                    val resolved = runCatching { runInterruptible(Dispatchers.IO) { client.resolveService(ide.filePath) } }.getOrNull()
                    if (resolved != null && item.scope?.id != resolved.id) {
                        withContext(Dispatchers.EDT) {
                            val found = (0 until scopeBox.itemCount).map { scopeBox.getItemAt(it) }.firstOrNull { it.scope?.id == resolved.id && !it.serviceOnly }
                            if (found != null) {
                                loadingScopes = true
                                try { scopeBox.selectedItem = found } finally { loadingScopes = false }
                                target = found
                            }
                        }
                    }
                }
                val request = ChatRequest(
                    messages = history.toList(),
                    projectId = target.projectId,
                    serviceId = target.scope?.takeIf { it.kind == ScopeKind.SERVICE }?.id,
                    serviceOnly = target.serviceOnly,
                    chatId = chatId,
                    ide = ide,
                )
                try {
                    runInterruptible(Dispatchers.IO) {
                        client.chat(request) { event ->
                            when (event) {
                                is ChatEvent.Started -> chatId = event.chatId
                                is ChatEvent.Retrieved -> SwingUtilities.invokeLater {
                                    statusLabel.text = if (event.fragments == 0) "В базе знаний не нашлось подходящих фрагментов"
                                    else "Найдено фрагментов: ${event.fragments}. Модель пишет ответ…"
                                }
                                is ChatEvent.Delta -> {
                                    synchronized(answer) { answer.append(event.text) }
                                    answerView.scheduleRender { synchronized(answer) { answer.toString() } }
                                }
                                is ChatEvent.Citations -> {
                                    citations = event.citations
                                    invalid = event.invalid
                                }
                                is ChatEvent.Error -> failure = event.message
                                is ChatEvent.Done -> Unit
                                // Чат пока шлёт только вопросы (режим по умолчанию); агент в окне чата — задача 5.6
                                is ChatEvent.Mode, is ChatEvent.ToolCall, is ChatEvent.ToolResult, is ChatEvent.Changes -> Unit
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    service.reportFailure(client, e)
                    throw e
                }
            } catch (_: CancellationException) {
                stopped = true
            } catch (e: Exception) {
                failure = e.message ?: e.javaClass.simpleName
            }
            withContext(Dispatchers.EDT + NonCancellable) {
                val text = answer.toString()
                if (text.isNotEmpty()) history += ChatMessage(ChatRole.ASSISTANT, text)
                else history.removeLastOrNull()
                val tail = buildString {
                    if (stopped) append("\n\n_").append(TribeBundle.message("chat.stopped")).append("_")
                    failure?.let { append("\n\n**").append(TribeBundle.message("chat.error", it)).append("**") }
                }
                answerView.setMarkdown(text + tail, citations, invalid)
                statusLabel.text = ""
                running = null
                setBusy(false)
            }
        }
    }

    private fun showHistory() {
        val item = selectedScope()
        scope.coreThen(project, "TribeKnows: история", { it.chats(item.projectId) }) { chats ->
            if (chats.isEmpty()) {
                notifyInfo(project, "TribeKnows", "История диалогов пуста")
                return@coreThen
            }
            val step = object : BaseListPopupStep<dev.tribeknows.protocol.ChatSummary>("История диалогов", chats) {
                override fun getTextFor(value: dev.tribeknows.protocol.ChatSummary) =
                    value.title + "  ·  " + java.text.SimpleDateFormat("dd.MM HH:mm").format(java.util.Date(value.updatedAt))

                override fun onChosen(selectedValue: dev.tribeknows.protocol.ChatSummary, finalChoice: Boolean): PopupStep<*>? {
                    doFinalStep { openChat(selectedValue.id) }
                    return FINAL_CHOICE
                }
            }
            JBPopupFactory.getInstance().createListPopup(step).showUnderneathOf(historyButton)
        }
    }

    private fun openChat(id: String) {
        if (running != null) return
        scope.coreThen(project, "TribeKnows: история", { it.chatHistory(id) }) { h ->
            history.clear()
            messagesPanel.removeAll()
            chatId = h.chat.id
            for (m in h.messages) {
                history += ChatMessage(m.role, m.text)
                addMessage(m.role).setMarkdown(m.text, m.citations)
            }
            messagesPanel.revalidate()
        }
    }

    private fun addMessage(role: ChatRole): MessageView {
        val view = MessageView(role)
        messagesPanel.add(view)
        messagesPanel.revalidate()
        scrollToBottom()
        return view
    }

    private fun scrollToBottom() = SwingUtilities.invokeLater {
        val bar = scroll.verticalScrollBar
        bar.value = bar.maximum
    }

    private fun setBusy(busy: Boolean) {
        sendButton.isEnabled = !busy
        newChatButton.isEnabled = !busy
        historyButton.isEnabled = !busy
        scopeBox.isEnabled = !busy
        stopButton.isEnabled = busy
        if (!busy) input.requestFocusInWindow()
    }

    override fun dispose() {
        running?.cancel()
        ChatLauncher.unregister(project, this)
    }

    /** Одно сообщение: заголовок и HTML-текст. Пока идёт ответ, перерисовка не чаще раза в 100 мс. */
    private inner class MessageView(private val role: ChatRole) : JPanel(BorderLayout()) {
        private var citations: List<Citation> = emptyList()
        private var pending: (() -> String)? = null
        private val timer = Timer(100) { pending?.let { render(it(), false) }; pending = null }.apply { isRepeats = false }

        private var lastWidth = -1
        private val pane = object : JEditorPane() {
            /** Высота по текущей ширине сообщения, а не по длине самой длинной строки. */
            override fun getPreferredSize(): java.awt.Dimension {
                val w = this@MessageView.width
                if (w <= 0) return super.getPreferredSize()
                val ins = insets
                val root = getUI().getRootView(this)
                root.setSize((w - ins.left - ins.right).coerceAtLeast(1).toFloat(), Int.MAX_VALUE.toFloat())
                val h = root.getPreferredSpan(javax.swing.text.View.Y_AXIS) + ins.top + ins.bottom
                return java.awt.Dimension(w, kotlin.math.ceil(h).toInt())
            }
            override fun getMinimumSize() = java.awt.Dimension(0, preferredSize.height)
        }.apply {
            isEditable = false
            isOpaque = false
            editorKit = HTMLEditorKitBuilder().withWordWrapViewFactory().build()
            putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
            addHyperlinkListener { e ->
                if (e.eventType != HyperlinkEvent.EventType.ACTIVATED) return@addHyperlinkListener
                val desc = e.description.orEmpty()
                if (desc.startsWith(MarkdownRenderer.CITE_SCHEME)) {
                    val n = desc.removePrefix(MarkdownRenderer.CITE_SCHEME).toIntOrNull()
                    citations.firstOrNull { it.number == n }?.let { SourceOpener.open(project, it.link) }
                } else if (e.url != null) {
                    com.intellij.ide.BrowserUtil.browse(e.url)
                }
            }
        }

        init {
            isOpaque = false
            val title = JBLabel(if (role == ChatRole.USER) TribeBundle.message("chat.you") else TribeBundle.message("chat.assistant")).apply {
                font = font.deriveFont(java.awt.Font.BOLD)
                icon = if (role == ChatRole.USER) AllIcons.General.User else AllIcons.Nodes.Plugin
            }
            add(title, BorderLayout.NORTH)
            add(pane, BorderLayout.CENTER)
            // Ширина изменилась — пересчитать переносы и высоту.
            addComponentListener(object : java.awt.event.ComponentAdapter() {
                override fun componentResized(e: java.awt.event.ComponentEvent) {
                    if (width != lastWidth) {
                        lastWidth = width
                        revalidate()
                    }
                }
            })
        }

        override fun getMinimumSize(): java.awt.Dimension = java.awt.Dimension(0, super.getMinimumSize().height)

        fun scheduleRender(text: () -> String) {
            SwingUtilities.invokeLater {
                pending = text
                if (!timer.isRunning) timer.start()
            }
        }

        fun setMarkdown(text: String, citations: List<Citation>, invalid: List<Int> = emptyList()) {
            timer.stop()
            pending = null
            this.citations = citations
            val sources = if (citations.isEmpty()) "" else buildString {
                append("\n\n**Источники**\n\n")
                citations.forEach { c ->
                    append("- [\\[${c.number}\\]](${MarkdownRenderer.CITE_SCHEME}${c.number}) ")
                    append(c.link.label().replace("[", "\\[").replace("]", "\\]"))
                    c.link.serviceName?.let { append(" · сервис ").append(it) }
                    append('\n')
                }
            }
            val warning = if (invalid.isEmpty()) "" else "\n\n_Модель сослалась на несуществующие источники: ${invalid.joinToString()}. Проверьте эти утверждения._"
            render(text + warning + sources, linkCitations = citations.isNotEmpty())
        }

        private fun render(markdown: String, linkCitations: Boolean) {
            val body = MarkdownRenderer.toHtml(markdown, linkCitations)
            pane.text = "<html><head><style>${MarkdownRenderer.css()}</style></head>$body</html>"
            revalidate()
            scrollToBottom()
        }
    }
}

/**
 * Список сообщений по ширине видимой области: без этого текст ответа не переносится
 * и уезжает вправо под горизонтальную прокрутку. Ширина меняется вместе с окном.
 */
private class WidthTrackingPanel(layout: java.awt.LayoutManager) : JPanel(layout), javax.swing.Scrollable {
    override fun getPreferredScrollableViewportSize(): java.awt.Dimension = preferredSize
    override fun getScrollableUnitIncrement(r: java.awt.Rectangle, orientation: Int, direction: Int) = JBUI.scale(16)
    override fun getScrollableBlockIncrement(r: java.awt.Rectangle, orientation: Int, direction: Int) =
        if (orientation == javax.swing.SwingConstants.VERTICAL) r.height else r.width
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
}
