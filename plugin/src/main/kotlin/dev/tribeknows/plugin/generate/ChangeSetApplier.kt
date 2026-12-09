package dev.tribeknows.plugin.generate

import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerEx
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiManager
import com.intellij.psi.codeStyle.CodeStyleManager
import dev.tribeknows.plugin.ui.TribeProjectScope
import dev.tribeknows.plugin.ui.notifyError
import dev.tribeknows.protocol.ChangeSet
import dev.tribeknows.protocol.FileAction
import dev.tribeknows.protocol.FileChange
import dev.tribeknows.protocol.FileProblem
import dev.tribeknows.protocol.GenerateRequest
import dev.tribeknows.protocol.GenerationKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Path

/**
 * Применение набора изменений (FR-7.5) одной командой: весь набор отменяется одним Undo.
 * Новые файлы форматируются по настройкам IDE. После применения — полная проверка анализатором IDE (FR-7.6).
 */
object ChangeSetApplier {
    fun apply(project: Project, set: ChangeSet, files: List<FileChange>) {
        val written = ArrayList<VirtualFile>()
        var deleted = 0
        // Пользователь видит в диалоге относительный путь, а применяется абсолютный: они должны совпадать
        files.firstOrNull { !consistent(it) }?.let {
            notifyError(project, "TribeKnows: применение", "Путь ${it.path} не совпадает с ${it.absolutePath}: набор не применён")
            return
        }
        try {
            WriteCommandAction.writeCommandAction(project)
                .withName("TribeKnows: ${set.title}")
                .withGroupId("tribeknows-${set.id}")
                .run<Throwable> {
                    for (f in files) {
                        val path = Path.of(f.absolutePath)
                        if (f.action == FileAction.DELETE) {
                            // Удаление тоже отменяется общим Undo команды; каталоги не удаляются
                            val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path) ?: continue
                            if (vf.isDirectory) throw IllegalStateException("${f.path} — каталог: удаляются только файлы")
                            vf.delete(this)
                            deleted++
                            continue
                        }
                        val dir = VfsUtil.createDirectoryIfMissing(path.parent.toString())
                            ?: throw IllegalStateException("Не удалось создать папку ${path.parent}")
                        val name = path.fileName.toString()
                        val file = dir.findChild(name) ?: dir.createChildData(this, name)
                        val document = FileDocumentManager.getInstance().getDocument(file)
                            ?: throw IllegalStateException("Файл $name не текстовый")
                        document.setText(StringUtil.convertLineSeparators(f.content))
                        PsiDocumentManager.getInstance(project).commitDocument(document)
                        // Новый файл — целиком по стилю IDE; в изменённом форматирование чужого кода не трогаем
                        if (f.action == FileAction.CREATE) {
                            PsiManager.getInstance(project).findFile(file)?.let { CodeStyleManager.getInstance(project).reformat(it) }
                        }
                        written += file
                    }
                }
        } catch (e: Throwable) {
            notifyError(project, "TribeKnows: применение", e.message ?: e.javaClass.simpleName)
            return
        }
        // Анализатор IDE проверяет только открытые файлы: открываем все применённые, первый — на переднем плане
        written.reversed().forEachIndexed { i, vf -> FileEditorManager.getInstance(project).openFile(vf, i == written.lastIndex) }
        check(project, set, files.filter { it.action != FileAction.DELETE }.map { it.path }, written, deleted)
    }

    /** Относительный путь без `..` и абсолютный путь, который им заканчивается. */
    private fun consistent(f: FileChange): Boolean = runCatching {
        val rel = Path.of(f.path).normalize()
        val abs = Path.of(f.absolutePath)
        !rel.isAbsolute && rel.none { it.toString() == ".." } && abs.isAbsolute && abs.normalize() == abs && abs.endsWith(rel)
    }.getOrDefault(false)

    /** Ждёт окончания анализа применённых файлов и собирает ошибки; есть ошибки — предлагает «Исправить». */
    private fun check(project: Project, set: ChangeSet, paths: List<String>, files: List<VirtualFile>, deleted: Int) {
        project.service<TribeProjectScope>().scope.launch {
            val deadline = System.currentTimeMillis() + 60_000
            val analyzer = DaemonCodeAnalyzerEx.getInstanceEx(project)
            while (System.currentTimeMillis() < deadline) {
                val finished = readAction {
                    files.all { vf -> PsiManager.getInstance(project).findFile(vf)?.let { analyzer.isErrorAnalyzingFinished(it) } ?: true }
                }
                if (finished) break
                delay(1_000)
            }
            val problems = readAction {
                files.zip(paths).flatMap { (vf, path) ->
                    val document = FileDocumentManager.getInstance().getDocument(vf) ?: return@flatMap emptyList()
                    val found = ArrayList<FileProblem>()
                    DaemonCodeAnalyzerEx.processHighlights(document, project, HighlightSeverity.ERROR, 0, document.textLength) { info ->
                        info.description?.let { found += FileProblem(path, document.getLineNumber(info.startOffset) + 1, it) }
                        true
                    }
                    found.distinctBy { it.line to it.message }.take(30)
                }
            }
            withContext(Dispatchers.EDT) { report(project, set, files, deleted, problems) }
        }
    }

    private fun report(project: Project, set: ChangeSet, files: List<VirtualFile>, deleted: Int, problems: List<FileProblem>) {
        if (problems.isEmpty()) {
            val removed = if (deleted > 0) ", удалено: $deleted" else ""
            Notifications.Bus.notify(
                Notification("TribeKnows", "TribeKnows", "Применено файлов: ${files.size}$removed. Анализатор IDE ошибок не нашёл. Отменить — Edit → Undo.", NotificationType.INFORMATION),
                project,
            )
            return
        }
        val n = Notification(
            "TribeKnows",
            "TribeKnows: проблемы в сгенерированном коде",
            "Анализатор IDE нашёл ошибок: ${problems.size} в ${problems.map { it.path }.distinct().size} файлах. " +
                "Можно отправить их модели на исправление или отменить применение (Edit → Undo).",
            NotificationType.WARNING,
        )
        n.addAction(NotificationAction.createSimpleExpiring("Исправить") {
            // Модель получает файлы в том виде, в каком они сейчас в редакторе, вместе с ошибками IDE
            val current = set.copy(files = set.files.filter { it.action != FileAction.DELETE }.mapNotNull { f ->
                val vf = files.firstOrNull { it.path == Path.of(f.absolutePath).toString().replace('\\', '/') || it.path.endsWith(f.path) } ?: return@mapNotNull null
                f.copy(content = FileDocumentManager.getInstance().getDocument(vf)?.text ?: f.content, problems = emptyList())
            })
            GenerationRunner.run(project, GenerateRequest(GenerationKind.FIX, serviceId = set.serviceId, previous = current, problems = problems), "TribeKnows: исправление")
        })
        Notifications.Bus.notify(n, project)
    }
}
