package dev.tribeknows.plugin.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import dev.tribeknows.plugin.core.IdeContexts
import dev.tribeknows.plugin.generate.GenerationRunner
import dev.tribeknows.protocol.GenerateRequest
import dev.tribeknows.protocol.GenerationKind

/** Файл Java или Kotlin из редактора или дерева проекта. */
private fun sourceFile(e: AnActionEvent): VirtualFile? =
    e.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { !it.isDirectory && it.isInLocalFileSystem && (it.extension == "java" || it.extension == "kt") }

/** Несохранённый текст открытого файла: генерация видит то, что в редакторе. */
private fun unsavedText(file: VirtualFile): String? {
    val manager = FileDocumentManager.getInstance()
    val document = manager.getCachedDocument(file) ?: return null
    return if (manager.isDocumentUnsaved(document)) document.text else null
}

/** Тесты для класса или метода под курсором (FR-7.1, FR-10.4). */
class GenerateTestsAction : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = sourceFile(e) ?: return
        // Курсор в методе — тесты для этого метода; иначе для всего класса
        val method = e.getData(CommonDataKeys.EDITOR)?.let { IdeContexts.of(project, it)?.symbol }
            ?.split('.', ' ', '›')?.filter { it.isNotBlank() }?.takeIf { it.size >= 2 }?.last()
            ?.takeIf { it.first().isLowerCase() }
        val title = "TribeKnows: тесты для ${file.nameWithoutExtension}" + (method?.let { ".$it" } ?: "")
        GenerationRunner.run(project, GenerateRequest(GenerationKind.TESTS, targetPath = file.path, targetText = unsavedText(file), method = method), title)
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && sourceFile(e) != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}

/** CRUD-обвязка для сущности по слоям соседней сущности (FR-7.1, FR-10.4). */
class GenerateCrudAction : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = sourceFile(e) ?: return
        GenerationRunner.run(project, GenerateRequest(GenerationKind.CRUD, targetPath = file.path, targetText = unsavedText(file)), "TribeKnows: CRUD для ${file.nameWithoutExtension}")
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && sourceFile(e) != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}

/** Свободный запрос на генерацию (FR-7.1): модель сама планирует файлы, опираясь на заметки и похожий код. */
class GenerateCodeAction : AnAction(), DumbAware {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val instruction = Messages.showMultilineInputDialog(
            project,
            "Что сгенерировать? Например: «добавь эндпоинт поиска владельцев по фамилии с тестом».\nКод будет в стиле сервиса; перед записью вы увидите diff.",
            "TribeKnows: генерация кода",
            "",
            null,
            null,
        )?.trim()
        if (instruction.isNullOrEmpty()) return
        val file = sourceFile(e)
        val serviceRoot = project.basePath
        GenerationRunner.run(
            project,
            GenerateRequest(GenerationKind.FREE, targetPath = file?.path ?: serviceRoot, targetText = file?.let { unsavedText(it) }, instruction = instruction),
            "TribeKnows: генерация кода",
        )
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT
}
