// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.actions

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.components.service
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.util.concurrency.AppExecutorUtil
import com.openai.codex.jetbrains.settings.AiCodeSettings
import com.openai.codex.jetbrains.terminal.AI_CODE_NAME
import com.openai.codex.jetbrains.terminal.CodexAccountCheck
import com.openai.codex.jetbrains.terminal.CodexAccountProfile
import com.openai.codex.jetbrains.terminal.CodexReviewTerminalLauncher
import com.openai.codex.jetbrains.terminal.CodexSignInStatus
import com.openai.codex.jetbrains.terminal.checkCodexAccount
import com.openai.codex.jetbrains.terminal.findSystemCodex
import java.awt.GridLayout
import java.nio.file.Path
import java.nio.file.Paths
import javax.swing.Action
import javax.swing.JPanel
import javax.swing.SwingUtilities

class OpenCodexTerminalAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val projectRoot = project.basePath?.let(Paths::get)?.toAbsolutePath()?.normalize()
        if (projectRoot == null) {
            notify(project, "Open a local project, then try Codex again.")
            return
        }

        val launcher = project.getService(CodexReviewTerminalLauncher::class.java)
        if (launcher == null) {
            notify(project, "JetBrains Terminal is unavailable. Enable the bundled Terminal plugin, then try Codex again.")
            return
        }

        val roots = project.getService(CodexGitRootLookup::class.java)
            ?.find(projectRoot, event.getData(CommonDataKeys.VIRTUAL_FILE))
        val dialog = AccountChooserDialog(project, projectRoot, roots)
        dialog.show()
        val profile = CodexAccountProfile.entries.getOrNull(dialog.exitCode - DialogWrapper.NEXT_USER_EXIT_CODE) ?: return
        val workingDirectory = dialog.selectedDirectory ?: return
        openSelectedProfile(project, workingDirectory, launcher, profile, dialog.showAccountEmail)
    }

    private fun openSelectedProfile(
        project: Project,
        workingDirectory: Path,
        launcher: CodexReviewTerminalLauncher,
        profile: CodexAccountProfile,
        showAccountEmail: Boolean,
    ) {
        ProgressManager.getInstance().run(object : Task.Modal(project, "Locating Codex CLI", true) {
            private var configuredPath = ""
            private var requiresSystem = false
            private var executable: Path? = null

            override fun run(indicator: ProgressIndicator) {
                val settings = service<AiCodeSettings>()
                configuredPath = settings.systemCodexPath
                requiresSystem = !settings.appServerSelection(profile).requiresBundled
                if (requiresSystem) executable = runCatching { findSystemCodex(configuredPath) }.getOrNull()
            }

            override fun onSuccess() {
                if (project.isDisposed) return
                if (requiresSystem && executable == null) {
                    val message = if (configuredPath.isBlank()) "Install Codex CLI and reopen AI Code."
                    else "Check the Codex CLI path in Settings > Tools > AI Code."
                    InstallationDialog(project, message).show()
                    return
                }
                runCatching { launcher.open(workingDirectory, profile, showAccountEmail, executable) }.onFailure {
                    Logger.getInstance(OpenCodexTerminalAction::class.java).warn("Could not start the AI Code terminal", it)
                    notify(project, it.message?.let(StringUtil::escapeXmlEntities) ?: "Could not start the AI Code terminal.")
                }
            }
        })
    }

    override fun update(event: AnActionEvent) {
        event.presentation.putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, false)
        event.presentation.isEnabledAndVisible = event.project != null
    }

    private fun notify(project: Project, message: String) {
        NotificationGroupManager.getInstance().getNotificationGroup(AI_CODE_NAME)
            .createNotification(message, NotificationType.WARNING)
            .notify(project)
    }
}

private const val CODEX_CLI_INSTALLATION = "https://learn.chatgpt.com/docs/codex/cli#install-codex"

private class InstallationDialog(project: Project, private val message: String) : DialogWrapper(project) {
    init {
        title = "Open $AI_CODE_NAME"
        init()
        setOKButtonText("How to install Codex CLI")
    }

    override fun createCenterPanel() = JBLabel(message)

    override fun doOKAction() {
        BrowserUtil.browse(CODEX_CLI_INSTALLATION)
        super.doOKAction()
    }
}

private class AccountChooserDialog(
    private val project: Project,
    private val projectRoot: Path,
    roots: CodexGitRoots?,
) : DialogWrapper(project) {
    private val chooserConsent = JBCheckBox("Check sign-in and show both Codex account emails")
    private val emailCheckbox = JBCheckBox("Show the selected Codex account email in this tab")
    private val directoryChooser = roots?.takeIf { it.directories.any { root -> root != projectRoot } }?.let { git ->
        ComboBox((git.directories + listOf(projectRoot)).distinct().toTypedArray()).apply {
            selectedItem = git.initialDirectory
        }
    }
    private val profileActions = CodexAccountProfile.entries.associateWith { profile ->
        DialogWrapperExitAction(profile.displayName, NEXT_USER_EXIT_CODE + profile.ordinal).apply {
            isEnabled = selectedDirectory != null
        }
    }
    private var accountCheck: EmptyProgressIndicator? = null
    val showAccountEmail: Boolean get() = emailCheckbox.isSelected
    val selectedDirectory: Path?
        get() = if (directoryChooser == null) projectRoot else directoryChooser.selectedItem as? Path

    init {
        title = "Open $AI_CODE_NAME"
        init()
        directoryChooser?.addActionListener {
            profileActions.values.forEach { it.isEnabled = selectedDirectory != null }
        }
        chooserConsent.addItemListener {
            clearAccountCheck()
            if (chooserConsent.isSelected) startAccountCheck() else pack()
        }
    }

    override fun createCenterPanel() = JPanel(GridLayout(0, 1, 0, 6)).apply {
        directoryChooser?.let { chooser ->
            add(JBLabel("Working directory").apply { labelFor = chooser })
            add(chooser)
        }
        add(JBLabel("Choose the Codex account for the new tab."))
        add(chooserConsent)
        add(JBLabel("These details are shown only in this chooser."))
        add(emailCheckbox)
        add(JBLabel("AI Code displays the email in the terminal footer until the tab closes."))
    }

    override fun createActions(): Array<Action> {
        val profiles = profileActions.values.toList()
        profiles.first().putValue(DEFAULT_ACTION, true)
        return (profiles + cancelAction).toTypedArray()
    }

    private fun startAccountCheck() {
        val indicator = EmptyProgressIndicator()
        accountCheck = indicator
        for ((profile, action) in profileActions) {
            getButton(action)?.text = "${profile.displayName} · Checking sign-in…"
            AppExecutorUtil.getAppExecutorService().execute {
                indicator.checkCanceled()
                val settings = service<AiCodeSettings>()
                val executable = if (settings.appServerSelection(profile).requiresBundled) null
                else runCatching { findSystemCodex(settings.systemCodexPath) }.getOrNull()
                val result = executable?.let { checkCodexAccount(projectRoot, profile, it, indicator) }
                    ?: CodexAccountCheck(CodexSignInStatus.UNAVAILABLE)
                SwingUtilities.invokeLater {
                    if (accountCheck !== indicator || project.isDisposed) return@invokeLater
                    val label = listOfNotNull(profile.displayName, result.email, result.status.displayText)
                    getButton(action)?.text = label.joinToString(" · ")
                    pack()
                }
            }
        }
        pack()
    }

    private fun clearAccountCheck() {
        accountCheck?.cancel()
        accountCheck = null
        for ((profile, action) in profileActions) getButton(action)?.text = profile.displayName
    }

    override fun dispose() {
        clearAccountCheck()
        super.dispose()
    }
}
