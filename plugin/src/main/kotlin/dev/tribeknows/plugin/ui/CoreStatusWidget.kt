package dev.tribeknows.plugin.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.util.Consumer
import dev.tribeknows.plugin.TribeBundle
import dev.tribeknows.plugin.core.CoreUiState
import dev.tribeknows.plugin.core.TribeCoreService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Component
import java.awt.event.MouseEvent

class CoreStatusWidgetFactory : StatusBarWidgetFactory {
    override fun getId(): String = CoreStatusWidget.ID
    override fun getDisplayName(): String = TribeBundle.message("widget.name")
    override fun createWidget(project: Project, scope: CoroutineScope): StatusBarWidget = CoreStatusWidget(project, scope)
}

/** Индикатор состояния ядра в строке статуса (FR-10.5). */
class CoreStatusWidget(private val project: Project, private val scope: CoroutineScope) :
    StatusBarWidget, StatusBarWidget.TextPresentation {

    private val service = TribeCoreService.getInstance()

    override fun ID(): String = ID

    override fun install(statusBar: StatusBar) {
        scope.launch {
            service.state.collect {
                withContext(Dispatchers.EDT) { statusBar.updateWidget(ID) }
            }
        }
    }

    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

    override fun getText(): String = TribeBundle.message("widget.text", stateName(service.state.value))

    override fun getTooltipText(): String = when (val s = service.state.value) {
        is CoreUiState.Unavailable -> TribeBundle.message("widget.tooltip.error", s.reason)
        else -> TribeBundle.message("widget.tooltip", stateName(s))
    }

    override fun getAlignment(): Float = Component.CENTER_ALIGNMENT

    override fun getClickConsumer(): Consumer<MouseEvent> = Consumer {
        when (service.state.value) {
            is CoreUiState.Unavailable, CoreUiState.Stopped -> service.ensureStartedAsync()
            else -> ToolWindowManager.getInstance(project).getToolWindow(TribeToolWindowFactory.ID)?.activate(null)
        }
    }

    companion object {
        const val ID = "TribeKnowsCore"

        fun stateName(state: CoreUiState): String = TribeBundle.message(
            when (state) {
                CoreUiState.Stopped -> "core.state.stopped"
                CoreUiState.Starting -> "core.state.starting"
                CoreUiState.Ready -> "core.state.ready"
                CoreUiState.Busy -> "core.state.busy"
                is CoreUiState.Unavailable -> "core.state.unavailable"
            }
        )
    }
}
