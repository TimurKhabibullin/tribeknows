package dev.tribeknows.plugin.core

import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Пересылает ядру пути изменённых файлов (FR-4.3) пачками с задержкой 2 секунды:
 * серия сохранений или переключение ветки уходит одним запросом.
 * Какие пути относятся к сервисам и какие исключены — решает ядро.
 */
class FileChangeForwarder : BulkFileListener {
    override fun after(events: List<VFileEvent>) {
        val paths = ArrayList<String>()
        for (e in events) {
            if (e.fileSystem !is LocalFileSystem) continue
            e.path.takeIf(::relevant)?.let(paths::add)
            when (e) {
                is VFileMoveEvent -> e.oldPath.takeIf(::relevant)?.let(paths::add)
                is VFilePropertyChangeEvent -> if (e.isRename) e.oldPath.takeIf(::relevant)?.let(paths::add)
                is VFileCopyEvent -> {}
            }
        }
        if (paths.isNotEmpty()) Batch.add(paths)
    }

    private fun relevant(path: String): Boolean {
        val p = path.replace('\\', '/')
        return NOISE.none { p.contains(it) }
    }

    private object Batch {
        private val pending = LinkedHashSet<String>()
        private var job: Job? = null

        @Synchronized
        fun add(paths: List<String>) {
            pending.addAll(paths)
            if (job?.isActive == true) return
            val service = TribeCoreService.getInstance()
            job = service.scope.launch {
                delay(DELAY_MS)
                val batch = take()
                if (batch.isEmpty()) return@launch
                try {
                    service.callIfConnected { it.filesChanged(batch) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Ядро сверит файлы с диском при следующем старте
                }
            }
        }

        @Synchronized
        private fun take(): List<String> = pending.toList().also { pending.clear() }
    }

    companion object {
        private const val DELAY_MS = 2_000L

        /** Каталоги, изменения в которых ядру точно не нужны. */
        private val NOISE = listOf("/.git/", "/.idea/", "/.gradle/", "/build/", "/out/", "/target/", "/node_modules/", "/.kotlin/")
    }
}
