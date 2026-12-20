package com.openai.codex.jetbrains.bridge

import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

internal class JetBrainsFileChangeReviewPresenter(
    private val project: Project,
    private val tabName: String,
    private val allowSessionApply: Boolean,
) : FileChangeReviewPresenter {
    // Access only on the dispatch thread.
    private var active: Pair<ReviewDialog, () -> Boolean>? = null

    override fun present(
        review: FileChangeReview,
        isPending: () -> Boolean,
        complete: (FileChangeDecision) -> Unit,
    ) {
        ApplicationManager.getApplication().invokeLater({
            if (!isPending()) return@invokeLater
            val decision = if (project.isDisposed) FileChangeDecision.Reject else runCatching {
                val dialog = ReviewDialog(project, tabName, review, allowSessionApply, isPending)
                active = dialog to isPending
                try {
                    dialog.show()
                    dialog.decision
                } finally {
                    if (active?.first === dialog) active = null
                }
            }.getOrDefault(FileChangeDecision.Reject)
            complete(decision)
        }, ModalityState.nonModal())
    }

    override fun dismissInactive() {
        ApplicationManager.getApplication().invokeLater({
            active?.let { (dialog, isPending) ->
                if (project.isDisposed || !isPending()) dialog.close(DialogWrapper.CANCEL_EXIT_CODE)
            }
        }, ModalityState.any())
    }

    override fun feedbackUnconfirmed(comment: String) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val notification = NotificationGroupManager.getInstance().getNotificationGroup("AI Code")
                .createNotification("Codex could not complete the rejection with feedback ($tabName).", NotificationType.WARNING)
            if (comment.isNotEmpty()) {
                notification.addAction(NotificationAction.createSimple("Copy comment") {
                    CopyPasteManager.getInstance().setContents(StringSelection(comment))
                })
            }
            notification.notify(project)
        }
    }

    private class ReviewDialog(
        project: Project,
        tabName: String,
        review: FileChangeReview,
        private val allowSessionApply: Boolean,
        private val isPending: () -> Boolean,
    ) : DialogWrapper(project) {
        var decision: FileChangeDecision = FileChangeDecision.Reject
            private set
        private val preview = JBTextArea(
            listOfNotNull(review.grantRoot?.let { "Requested write access: $it" }, review.reason, review.preview)
                .joinToString("\n\n"),
            14, 86,
        ).apply {
            isEditable = false
            font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
            caretPosition = 0
            accessibleContext.accessibleName = "Proposed file changes"
        }
        private val comment = JBTextArea(4, 86).apply {
            lineWrap = true
            wrapStyleWord = true
            accessibleContext.accessibleName = "Rejection comment"
        }
        private val applyForSession = object : AbstractAction("Apply for session") {
            override fun actionPerformed(event: ActionEvent) {
                if (isPending()) {
                    decision = FileChangeDecision.ApplyForSession
                    close(OK_EXIT_CODE)
                }
            }
        }
        private val rejectWithFeedback = object : AbstractAction("Reject with feedback") {
            override fun actionPerformed(event: ActionEvent) {
                val text = comment.text.trim()
                if (isPending() && text.isNotEmpty() && text.length <= MAX_FILE_CHANGE_FEEDBACK_LENGTH) {
                    decision = FileChangeDecision.Feedback(text)
                    close(OK_EXIT_CODE)
                }
            }
        }

        init {
            title = "Review Codex File Changes ($tabName)"
            setOKButtonText("Apply")
            setCancelButtonText("Reject")
            okAction.putValue(DEFAULT_ACTION, false)
            cancelAction.putValue(DEFAULT_ACTION, true)
            rejectWithFeedback.isEnabled = false
            comment.document.addDocumentListener(object : DocumentAdapter() {
                override fun textChanged(event: DocumentEvent) {
                    val text = comment.text.trim()
                    rejectWithFeedback.isEnabled = text.isNotEmpty() && text.length <= MAX_FILE_CHANGE_FEEDBACK_LENGTH
                }
            })
            init()
        }

        override fun createActions(): Array<Action> = if (allowSessionApply) {
            arrayOf(okAction, applyForSession, rejectWithFeedback, cancelAction)
        } else {
            arrayOf(okAction, rejectWithFeedback, cancelAction)
        }

        override fun doOKAction() {
            if (isPending()) {
                decision = FileChangeDecision.Apply
                super.doOKAction()
            }
        }

        override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            add(JBScrollPane(preview), BorderLayout.CENTER)
            add(JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                add(JLabel("Rejection comment").apply { labelFor = comment }, BorderLayout.NORTH)
                add(JBScrollPane(comment), BorderLayout.CENTER)
            }, BorderLayout.SOUTH)
        }

        override fun getPreferredFocusedComponent(): JComponent = comment
    }
}
