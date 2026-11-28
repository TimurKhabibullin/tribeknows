package dev.tribeknows.plugin.ui

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.util.ui.JBUI
import dev.tribeknows.plugin.core.CoreClient
import dev.tribeknows.plugin.core.TribeCoreService
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.ScopeKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Dimension
import javax.swing.JComponent

/**
 * Разрешает компоненту сужаться до [minWidth]. В Swing минимальная ширина подписи или списка равна полной
 * ширине текста, и одна длинная подсказка не даёт сузить окно инструментов. Сжатая подпись обрезается многоточием.
 */
fun <T : JComponent> T.shrinkable(minWidth: Int = 0): T = apply { minimumSize = Dimension(JBUI.scale(minWidth), 0) }

/** Минимальная ширина вкладок окна TribeKnows. */
const val PANEL_MIN_WIDTH = 220

/** Область в списках выбора: проект целиком или сервис. `scope == null` — без базы знаний. */
data class ScopeItem(val scope: Scope?, val label: String, val projectId: String?) {
    override fun toString(): String = label

    companion object {
        val NONE = ScopeItem(null, "Без базы знаний — обычный диалог с моделью", null)

        /** Все области реестра: проект, затем его сервисы. */
        fun all(client: CoreClient): List<ScopeItem> = client.projects().flatMap { p ->
            listOf(ScopeItem(Scope.project(p.id), "${p.name} — весь проект", p.id)) +
                client.services(p.id).map { s -> ScopeItem(Scope.service(s.id), "${p.name} › ${s.name}", p.id) }
        }
    }
}

/**
 * Запрос к ядру в фоне и обработка результата в потоке интерфейса.
 * Ошибка показывается уведомлением — интерфейс не зависает и не теряет сообщение.
 */
fun CoroutineScope.core(
    project: Project?,
    title: String,
    request: (CoreClient) -> Unit = {},
): Job = coreThen(project, title, request) {}

fun <T> CoroutineScope.coreThen(
    project: Project?,
    title: String,
    request: (CoreClient) -> T,
    onResult: (T) -> Unit,
): Job = launch {
    try {
        val result = TribeCoreService.getInstance().call(request)
        withContext(Dispatchers.EDT) { onResult(result) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        notifyError(project, title, e.message ?: e.javaClass.simpleName)
    }
}

fun notifyError(project: Project?, title: String, message: String) {
    Notifications.Bus.notify(Notification("TribeKnows", title, message, NotificationType.ERROR), project)
}

fun notifyInfo(project: Project?, title: String, message: String) {
    Notifications.Bus.notify(Notification("TribeKnows", title, message, NotificationType.INFORMATION), project)
}

fun Scope.isProject() = kind == ScopeKind.PROJECT
