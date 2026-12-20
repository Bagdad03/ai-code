package com.openai.codex.jetbrains.bridge

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import javax.swing.JComponent

internal class JetBrainsGitReviewPresenter(private val project: Project, private val tabName: String) : GitReviewPresenter {
    // Access only on the dispatch thread.
    private var active: Pair<GitDialog, () -> Boolean>? = null

    override fun present(confirmation: GitConfirmation, isPending: () -> Boolean, complete: (Boolean) -> Unit) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || !isPending()) {
                complete(false)
                return@invokeLater
            }
            val approved = runCatching {
                val dialog = GitDialog(project, tabName, confirmation)
                active = dialog to isPending
                try {
                    dialog.showAndGet() && isPending()
                } finally {
                    if (active?.first === dialog) active = null
                }
            }.getOrDefault(false)
            complete(approved)
        }
    }

    override fun dismissInactive() {
        ApplicationManager.getApplication().invokeLater({
            active?.let { (dialog, isPending) ->
                if (project.isDisposed || !isPending()) dialog.close(DialogWrapper.CANCEL_EXIT_CODE)
            }
        }, ModalityState.any())
    }

    private class GitDialog(project: Project, tabName: String, confirmation: GitConfirmation) : DialogWrapper(project) {
        private val details = JBTextArea(
            when (confirmation) {
                is GitConfirmation.Commit -> "Repository: ${confirmation.root}\nBranch: ${confirmation.branch}\n\n" +
                    "Files (repository-relative)\n${confirmation.files.joinToString("\n")}\n\nCommit message\n${confirmation.message}"
                is GitConfirmation.Push -> "Repository: ${confirmation.root}\nLocal branch: ${confirmation.sourceBranch}\n" +
                    "Remote: ${confirmation.remote} (${confirmation.endpoint})\nRemote branch: ${confirmation.destinationRef}\n" +
                    "Commit: ${confirmation.commit}"
            },
            12,
            72,
        ).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            caretPosition = 0
        }

        init {
            val action = if (confirmation is GitConfirmation.Commit) "Commit" else "Push"
            title = "Confirm Git $action ($tabName)"
            setOKButtonText(action)
            okAction.putValue(DEFAULT_ACTION, false)
            cancelAction.putValue(DEFAULT_ACTION, true)
            init()
        }

        override fun createCenterPanel(): JComponent = JBScrollPane(details)

        override fun getPreferredFocusedComponent(): JComponent = details

    }
}
