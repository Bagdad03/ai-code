package com.openai.codex.jetbrains.bridge

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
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
                val dialog = HttpsDialog(project, tabName, address, gitLab)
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

    private class HttpsDialog(project: Project, tabName: String, address: String, gitLab: Boolean) : DialogWrapper(project) {
        private val details = JBTextArea(
            "$address\n\n" + if (gitLab) "Allows reading the requested merge request information, including its result pages."
                else "Includes redirects to addresses allowed by network policy.",
            4,
            72,
        ).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            caretPosition = 0
        }

        init {
            title = if (gitLab) "Read GitLab Merge Requests? ($tabName)" else "Open This HTTPS Address? ($tabName)"
            setOKButtonText(if (gitLab) "Read" else "Open")
            okAction.putValue(DEFAULT_ACTION, false)
            cancelAction.putValue(DEFAULT_ACTION, true)
            init()
        }

        override fun createCenterPanel(): JComponent = JBScrollPane(details)
        override fun getPreferredFocusedComponent(): JComponent = details
    }
}
