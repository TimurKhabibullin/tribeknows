package dev.tribeknows.plugin.core

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.startup.ProjectActivity
import kotlinx.coroutines.CancellationException

/**
 * При открытии проекта поднимает ядро и подхватывает сервис из `.tribe/service.yaml` (FR-1.2),
 * чтобы первый вопрос не ждал запуска.
 */
class TribeStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        val service = TribeCoreService.getInstance()
        val dir = project.guessProjectDir()?.toNioPath()?.toString() ?: return service.ensureStartedAsync()
        try {
            service.call { it.discover(dir) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger<TribeStartupActivity>().info("TribeKnows: не удалось проверить ${'$'}dir: ${'$'}{e.message}")
        }
    }
}
