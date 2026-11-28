package dev.tribeknows.plugin.core

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNameIdentifierOwner
import dev.tribeknows.protocol.IdeContext

/**
 * Контекст из редактора для запроса (FR-6.4): файл, выделение, класс и метод под курсором.
 * Только API платформы: Java и Kotlin плагины не обязательны.
 */
object IdeContexts {
    private const val MAX_SELECTION = 6_000

    fun current(project: Project): IdeContext? {
        val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return null
        return of(project, editor)
    }

    fun of(project: Project, editor: Editor): IdeContext? = ReadAction.compute<IdeContext?, RuntimeException> {
        val document = editor.document
        val file = FileDocumentManager.getInstance().getFile(document) ?: return@compute null
        if (!file.isInLocalFileSystem) return@compute null
        val base = project.guessProjectDir()
        val display = base?.let { VfsUtilCore.getRelativePath(file, it) } ?: file.path
        val selection = editor.selectionModel.takeIf { it.hasSelection() }
        val text = selection?.selectedText?.takeIf { it.isNotBlank() }
        val caret = editor.caretModel.offset
        val psi = PsiDocumentManager.getInstance(project).getPsiFile(document)
        IdeContext(
            filePath = file.path,
            displayPath = display,
            language = psi?.language?.displayName ?: file.fileType.name,
            selection = text?.take(MAX_SELECTION),
            selectionStartLine = selection?.let { document.getLineNumber(it.selectionStart) + 1 },
            selectionEndLine = selection?.let { document.getLineNumber(maxOf(it.selectionStart, it.selectionEnd - 1)) + 1 },
            symbol = psi?.let { symbolAt(it, document, if (selection != null) selection.selectionStart else caret) },
            caretLine = document.getLineNumber(caret) + 1,
        )
    }

    /**
     * «Класс.метод» под курсором: ближайшие именованные элементы, занимающие несколько строк.
     * Локальные переменные однострочные и отсекаются этим же правилом — без знания языка.
     */
    private fun symbolAt(file: PsiFile, document: com.intellij.openapi.editor.Document, offset: Int): String? {
        var element: PsiElement? = file.findElementAt(offset.coerceAtMost(maxOf(0, document.textLength - 1)))
        val names = ArrayList<String>()
        while (element != null && element !is PsiFile && names.size < 2) {
            if (element is PsiNameIdentifierOwner) {
                val range = element.textRange
                val multiline = range != null && document.getLineNumber(range.startOffset) != document.getLineNumber(range.endOffset)
                val name = element.name
                if (multiline && !name.isNullOrBlank()) names += name
            }
            element = element.parent
        }
        return names.reversed().joinToString(".").ifEmpty { null }
    }
}
