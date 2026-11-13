package dev.tribeknows.plugin.core

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity

/** Поднимает ядро в фоне при открытии проекта, чтобы первый вопрос не ждал запуска. */
class TribeStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        TribeCoreService.getInstance().ensureStartedAsync()
    }
}
