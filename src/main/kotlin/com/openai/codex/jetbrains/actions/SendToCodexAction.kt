// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.actions

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.openai.codex.jetbrains.terminal.AI_CODE_NAME
import com.openai.codex.jetbrains.terminal.CodexReviewTerminalLauncher
import com.openai.codex.jetbrains.terminal.editorSelection
import java.nio.file.Path

class SendToCodexAction : AnAction(), DumbAware {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        val context = context(event)
        val hasLiveSession = context?.launcher?.let { launcher ->
            runCatching { launcher.hasLiveSession(context.workingDirectory) }.getOrDefault(false)
        } == true
        updateSendToCodexPresentation(
            presentation = event.presentation,
            hasEditorReference = context != null,
            hasLiveSession = hasLiveSession,
        )
        if (event.presentation.isEnabled) {
            event.presentation.description = "Stage the current file or selection in the selected AI Code session"
        }
    }

    override fun actionPerformed(event: AnActionEvent) {
        val context = context(event) ?: return
        val staged = runCatching {
            context.launcher?.stage(
                context.workingDirectory, "${context.reference} ", editorSelection(context.editor, context.workingDirectory),
            ) == true
        }.getOrDefault(false)
        if (!staged) {
            notify(context.project, "Select a running AI Code session, then try again.")
        }
    }

    private fun context(event: AnActionEvent): EditorContext? = runCatching {
        contextOrNull(event)
    }.getOrNull()

    private fun contextOrNull(event: AnActionEvent): EditorContext? {
        val project = event.project ?: return null
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return null
        val virtualFile = event.getData(CommonDataKeys.VIRTUAL_FILE)
            ?: FileDocumentManager.getInstance().getFile(editor.document)
            ?: return null
        val launcher = project.getService(CodexReviewTerminalLauncher::class.java)
        val workingDirectory = launcher?.activeWorkingDirectory() ?: project.basePath?.let(Path::of) ?: return null
        val selection = editor.selectionModel
        val reference = CodexEditorReference.create(
            projectRoot = workingDirectory,
            file = Path.of(virtualFile.path),
            documentText = editor.document.immutableCharSequence,
            selectionStart = selection.selectionStart.takeIf { selection.hasSelection() },
            selectionEnd = selection.selectionEnd.takeIf { selection.hasSelection() },
        ) ?: return null
        return EditorContext(
            project = project,
            workingDirectory = workingDirectory,
            editor = editor,
            reference = reference,
            launcher = launcher,
        )
    }

    private fun notify(project: Project, message: String) {
        NotificationGroupManager.getInstance().getNotificationGroup(AI_CODE_NAME)
            .createNotification(message, NotificationType.WARNING)
            .notify(project)
    }

    private data class EditorContext(
        val project: Project,
        val workingDirectory: Path,
        val editor: Editor,
        val reference: String,
        val launcher: CodexReviewTerminalLauncher?,
    )
}

internal fun updateSendToCodexPresentation(
    presentation: Presentation,
    hasEditorReference: Boolean,
    hasLiveSession: Boolean,
) {
    val available = hasEditorReference && hasLiveSession
    presentation.isEnabledAndVisible = available
}
