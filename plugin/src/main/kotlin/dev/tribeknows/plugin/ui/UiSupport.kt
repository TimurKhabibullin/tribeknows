package dev.tribeknows.plugin.ui

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.asContextElement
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
data class ScopeItem(
    val scope: Scope?,
    val label: String,
    val projectId: String?,
    /** Для чата: только сам сервис и общие документы проекта, без связанных сервисов (FR-5.4). */
    val serviceOnly: Boolean = false,
) {
    override fun toString(): String = label

    /** Ключ для запоминания выбора. */
    fun key(): String = scope?.toString()?.let { if (serviceOnly) "$it:only" else it } ?: "none"

    companion object {
        val NONE = ScopeItem(null, "Без базы знаний — обычный диалог с моделью", null)

        /** Все области реестра: проект, затем его сервисы. */
        fun all(client: CoreClient): List<ScopeItem> = client.projects().flatMap { p ->
            listOf(ScopeItem(Scope.project(p.id), "${p.name} — весь проект", p.id)) +
                client.services(p.id).map { s -> ScopeItem(Scope.service(s.id), "${p.name} › ${s.name}", p.id) }
        }

        /**
         * Области для чата (FR-5.3, FR-5.4): весь проект; сервис вместе со связанными сервисами;
         * если у сервиса есть связи — ещё и он один, без них.
         */
        fun forChat(client: CoreClient): List<ScopeItem> = client.projects().flatMap { p ->
            val links = runCatching { client.links(p.id) }.getOrDefault(emptyList()).filter { it.status != dev.tribeknows.protocol.LinkStatus.REJECTED }
            listOf(ScopeItem(Scope.project(p.id), "${p.name} — весь проект", p.id)) +
                client.services(p.id).flatMap { s ->
                    val linked = links.count { it.fromServiceId == s.id || it.toServiceId == s.id }
                    if (linked == 0) listOf(ScopeItem(Scope.service(s.id), "${p.name} › ${s.name}", p.id))
                    else listOf(
                        ScopeItem(Scope.service(s.id), "${p.name} › ${s.name} и связанные сервисы", p.id),
                        ScopeItem(Scope.service(s.id), "${p.name} › ${s.name} — только этот сервис", p.id, serviceOnly = true),
                    )
                }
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
    // По умолчанию ответ доставляется с модальностью вызывающего места: из модального диалога — пока он открыт,
    // иначе обработчик ждал бы закрытия диалога. Диалог, который загружает данные ещё до показа, передаёт any()
    modality: com.intellij.openapi.application.ModalityState = com.intellij.openapi.application.ModalityState.current(),
    onResult: (T) -> Unit,
): Job {
    return launch { coreCall(project, title, request, onResult, modality) }
}

private suspend fun <T> coreCall(
    project: Project?,
    title: String,
    request: (CoreClient) -> T,
    onResult: (T) -> Unit,
    modality: com.intellij.openapi.application.ModalityState,
) {
    try {
        val result = TribeCoreService.getInstance().call(request)
        withContext(Dispatchers.EDT + modality.asContextElement()) { onResult(result) }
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
