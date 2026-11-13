package dev.tribeknows.plugin.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import dev.tribeknows.plugin.TribeBundle
import dev.tribeknows.plugin.core.TribeCoreService
import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.ChatRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel

/**
 * Чат этапа 0: текстовая лента и поле ввода. Вопрос уходит модели без поиска по базе знаний.
 * Отрисовка Markdown и ссылки на источники появятся на этапе 1.
 */
class ChatPanel(private val scope: CoroutineScope, parent: Disposable) : JPanel(BorderLayout()), Disposable {
    private val transcript = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty(8)
        emptyText.text = TribeBundle.message("chat.stage0.note")
    }
    private val input = JBTextArea(3, 0).apply {
        lineWrap = true
        wrapStyleWord = true
        border = JBUI.Borders.empty(6)
        emptyText.text = TribeBundle.message("chat.placeholder")
    }
    private val sendButton = JButton(TribeBundle.message("chat.send"))
    private val stopButton = JButton(TribeBundle.message("chat.stop")).apply { isEnabled = false }
    private val clearButton = JButton(TribeBundle.message("chat.clear"))

    private val history = mutableListOf<ChatMessage>()
    private var running: Job? = null

    init {
        Disposer.register(parent, this)
        add(JBScrollPane(transcript), BorderLayout.CENTER)

        val buttons = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(4)
            add(sendButton)
            add(stopButton)
            add(clearButton)
        }
        val bottom = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.customLineTop(JBColor.border())
            add(JBScrollPane(input), BorderLayout.CENTER)
            add(buttons, BorderLayout.EAST)
        }
        add(bottom, BorderLayout.SOUTH)

        sendButton.addActionListener { send() }
        stopButton.addActionListener { running?.cancel() }
        clearButton.addActionListener { clear() }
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
    }

    private fun clear() {
        if (running != null) return
        history.clear()
        transcript.text = ""
    }

    private fun send() {
        val question = input.text.trim()
        if (question.isEmpty() || running != null) return
        input.text = ""
        history += ChatMessage(ChatRole.USER, question)
        append("${TribeBundle.message("chat.you")}:\n$question\n\n${TribeBundle.message("chat.assistant")}:\n")
        setBusy(true)

        val request = ChatRequest(history.toList())
        val answer = StringBuilder()
        running = scope.launch {
            var failure: String? = null
            var stopped = false
            try {
                val service = TribeCoreService.getInstance()
                val client = service.client()
                try {
                    runInterruptible(Dispatchers.IO) {
                        client.chat(request) { event ->
                            when (event) {
                                is ChatEvent.Delta -> {
                                    answer.append(event.text)
                                    // Событие приходит в фоновом потоке; порядок сохраняет очередь EDT
                                    javax.swing.SwingUtilities.invokeLater { append(event.text) }
                                }
                                is ChatEvent.Error -> failure = event.message
                                is ChatEvent.Done -> Unit
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    service.reportFailure(client, e)
                    throw e
                }
            } catch (e: CancellationException) {
                stopped = true
            } catch (e: Exception) {
                failure = e.message ?: e.javaClass.simpleName
            }
            // Завершение показываем и после отмены, поэтому NonCancellable
            withContext(Dispatchers.EDT + kotlinx.coroutines.NonCancellable) {
                if (answer.isNotEmpty()) history += ChatMessage(ChatRole.ASSISTANT, answer.toString())
                else history.removeLastOrNull() // вопрос без ответа не тащим в следующий запрос
                failure?.let { append((if (answer.isEmpty()) "" else "\n") + TribeBundle.message("chat.error", it)) }
                if (stopped) append((if (answer.isEmpty()) "" else " ") + TribeBundle.message("chat.stopped"))
                append("\n\n")
                running = null
                setBusy(false)
            }
        }
    }

    private fun setBusy(busy: Boolean) {
        sendButton.isEnabled = !busy
        clearButton.isEnabled = !busy
        stopButton.isEnabled = busy
        if (!busy) input.requestFocusInWindow()
    }

    private fun append(text: String) {
        transcript.append(text)
        transcript.caretPosition = transcript.document.length
    }

    override fun dispose() {
        running?.cancel()
    }
}
