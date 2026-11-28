package dev.tribeknows.plugin.ui

import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import dev.tribeknows.protocol.SourceLink
import java.nio.file.Files
import java.nio.file.Path

/** Переход по ссылке из ответа к источнику. */
object SourceOpener {
    private val TEXT_EXTENSIONS = setOf("md", "markdown", "txt", "text", "java", "kt", "kts", "yaml", "yml", "properties", "xml", "sql", "gradle")

    fun open(project: Project, link: SourceLink) {
        val path = Path.of(link.path)
        if (!Files.exists(path)) {
            notifyError(project, "TribeKnows", "Файл источника не найден: ${link.path}. Документ мог быть удалён из базы знаний.")
            return
        }
        val ext = path.fileName.toString().substringAfterLast('.', "").lowercase()
        if (ext in TEXT_EXTENSIONS) {
            val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
            if (file != null) {
                OpenFileDescriptor(project, file, ((link.lineStart ?: 1) - 1).coerceAtLeast(0), 0).navigate(true)
                return
            }
        }
        // PDF, Word и сохранённые страницы открываются программой по умолчанию; страница указана в подписи ссылки
        RevealFileAction.openFile(path)
    }
}
