package com.openai.codex.jetbrains.bridge

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.openai.codex.jetbrains.terminal.CodexAccountProfile
import java.net.URI
import javax.swing.JComponent

internal fun interface HttpsReadPresenter {
    fun present(address: String, isPending: () -> Boolean, complete: (Boolean) -> Unit)
    fun dismissInactive() = Unit
}

internal fun httpsAddressForDisplay(address: String): String? {
    if (address.length > 8192) return null
    val uri = runCatching { URI(address) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() || uri.rawUserInfo != null) return null
    return "https://${uri.rawAuthority}${uri.rawPath.ifEmpty { "/" }}" + if (uri.rawQuery != null) "?…" else ""
}

internal class JetBrainsHttpsReadPresenter(
    private val project: Project,
    private val tabName: String,
    private val gitLab: Boolean = false,
    private val firstGitLabReadProfile: CodexAccountProfile? = null,
) : HttpsReadPresenter {
    // Access only on the dispatch thread.
    private var active: Pair<HttpsDialog, () -> Boolean>? = null

    override fun present(address: String, isPending: () -> Boolean, complete: (Boolean) -> Unit) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || !isPending()) {
                complete(false)
                return@invokeLater
            }
            val approved = runCatching {
                val dialog = HttpsDialog(project, tabName, address, gitLab, firstGitLabReadProfile)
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

    private class HttpsDialog(
        project: Project,
        tabName: String,
        address: String,
        gitLab: Boolean,
        firstGitLabReadProfile: CodexAccountProfile?,
    ) : DialogWrapper(project) {
        private val details = JBTextArea(
            when {
                firstGitLabReadProfile != null ->
                    "GitLab host: ${URI(address).host}\n" +
                        "IDEA project: ${project.name}\n" +
                        "Codex profile: ${firstGitLabReadProfile.displayName}\n\n" +
                        "Allow and Read saves access to this host for this project and profile, " +
                        "then reads the requested merge request information using the saved glab login.\n\n$address"
                gitLab -> "$address\n\nAllows reading the requested merge request information, including its result pages."
                else -> "$address\n\nIncludes redirects to addresses allowed by network policy."
            },
            if (firstGitLabReadProfile != null) 9 else 4,
            72,
        ).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            caretPosition = 0
        }

        init {
            val (question, action) = when {
                firstGitLabReadProfile != null -> "Allow GitLab Access?" to "Allow and Read"
                gitLab -> "Read GitLab Merge Requests?" to "Read"
                else -> "Open This HTTPS Address?" to "Open"
            }
            title = "$question ($tabName)"
            setOKButtonText(action)
            okAction.putValue(DEFAULT_ACTION, false)
            cancelAction.putValue(DEFAULT_ACTION, true)
            init()
        }

        override fun createCenterPanel(): JComponent = JBScrollPane(details)
        override fun getPreferredFocusedComponent(): JComponent = details
    }
}
