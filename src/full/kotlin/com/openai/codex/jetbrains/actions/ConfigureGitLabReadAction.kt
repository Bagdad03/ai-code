package com.openai.codex.jetbrains.actions

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.concurrency.AppExecutorUtil
import com.openai.codex.jetbrains.bridge.GitLabCredentials
import com.openai.codex.jetbrains.bridge.GitLabTarget
import javax.swing.JComponent
import javax.swing.JPasswordField

class ConfigureGitLabReadAction : DumbAwareAction() {
    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val dialog = GitLabTokenDialog(project)
        if (!dialog.showAndGet()) return
        val host = checkNotNull(dialog.host())
        val token = dialog.takeToken()
        AppExecutorUtil.getAppExecutorService().execute {
            runCatching { GitLabCredentials.store(host, token) }.onFailure {
                ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed) {
                        Messages.showErrorDialog(project, "IDEA Password Safe could not update the token.", "AI Code GitLab")
                    }
                }
            }
        }
    }

    private class GitLabTokenDialog(project: Project) : DialogWrapper(project) {
        private val server = JBTextField(32)
        private val password = JPasswordField(32)

        init {
            title = "Configure AI Code GitLab Access"
            setOKButtonText("Save")
            init()
        }

        fun host(): String? {
            val name = server.text.trim()
            return name.takeIf { it.matches(Regex("[A-Za-z0-9.-]{1,253}")) }
                ?.let { GitLabTarget.fromMergeRequestUrl("https://$it/group/project/-/merge_requests/1")?.host }
        }

        fun takeToken(): String? {
            val chars = password.password
            password.text = ""
            return try {
                if (chars.isEmpty()) null else String(chars)
            } finally {
                chars.fill('\u0000')
            }
        }

        override fun doValidate(): ValidationInfo? =
            if (host() == null) ValidationInfo("Enter the GitLab hostname.", server) else null

        override fun getPreferredFocusedComponent(): JComponent = server

        override fun createCenterPanel(): JComponent = panel {
            row("GitLab hostname:") { cell(server) }
            row("Read API token:") { cell(password) }
            row { comment("Used when glab is unavailable. Leave the token empty to remove it.") }
        }
    }
}
