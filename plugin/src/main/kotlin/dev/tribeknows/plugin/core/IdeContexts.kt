package dev.tribeknows.plugin.core

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.TextRange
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
    private const val MAX_SELECTION = 12_000
    private val IDENTIFIER = Regex("[A-Za-z_$][\\w$.]*(\\(\\))?")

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
        val selected = editor.selectionModel.takeIf { it.hasSelection() && !it.selectedText.isNullOrBlank() }
        // Выделено одно имя (`OwnerDetails`) — это указание, о чём спрашивают, а не сам код:
        // модель без кода класса додумывает его поля. Берём класс или файл целиком
        val focus = selected?.selectedText?.trim()?.takeIf { it.length <= 80 && '\n' !in it && IDENTIFIER.matches(it) }
        val selection = selected?.takeIf { focus == null }
        val caret = selected?.selectionStart ?: editor.caretModel.offset
        val psi = PsiDocumentManager.getInstance(project).getPsiFile(document)
        // Без выделения «посмотри код» должно работать: берём весь файл, если он небольшой, иначе класс или метод под курсором
        val range: TextRange? = when {
            selection != null -> TextRange(selection.selectionStart, selection.selectionEnd)
            document.textLength in 1..MAX_SELECTION -> TextRange(0, document.textLength)
            psi != null -> enclosing(psi, document, caret)
            else -> null
        }
        val text = range?.let { document.getText(it) }?.takeIf { it.isNotBlank() }
        IdeContext(
            filePath = file.path,
            displayPath = display,
            language = psi?.language?.displayName ?: file.fileType.name,
            selection = text?.take(MAX_SELECTION),
            selectionStartLine = range?.let { document.getLineNumber(it.startOffset) + 1 },
            selectionEndLine = range?.let { document.getLineNumber(maxOf(it.startOffset, it.endOffset - 1)) + 1 },
            symbol = psi?.let { symbolAt(it, document, caret) }?.let { found -> if (focus != null && !found.endsWith(focus)) "$found › $focus" else found }
                ?: focus,
            caretLine = document.getLineNumber(caret) + 1,
            autoSelected = selection == null && text != null,
        )
    }

    /** Самый крупный именованный элемент под курсором, который ещё помещается в предел: класс, иначе метод. */
    private fun enclosing(file: PsiFile, document: com.intellij.openapi.editor.Document, offset: Int): TextRange? {
        var element: PsiElement? = file.findElementAt(offset.coerceAtMost(maxOf(0, document.textLength - 1)))
        var best: TextRange? = null
        while (element != null && element !is PsiFile) {
            if (element is PsiNameIdentifierOwner) {
                val r = element.textRange
                if (r != null && r.length <= MAX_SELECTION) best = r
            }
            element = element.parent
        }
        return best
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
