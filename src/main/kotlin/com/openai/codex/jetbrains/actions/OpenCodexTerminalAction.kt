// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.actions

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.components.service
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.progress.util.ProgressIndicatorUtils.awaitWithCheckCanceled
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.components.JBLabel
import com.intellij.util.concurrency.AppExecutorUtil
import com.openai.codex.jetbrains.bridge.BundledCodexLaunch
import com.openai.codex.jetbrains.settings.AiCodeSettings
import com.openai.codex.jetbrains.settings.AppServerSelection
import com.openai.codex.jetbrains.terminal.AI_CODE_NAME
import com.openai.codex.jetbrains.terminal.CodexAccountLookupResult
import com.openai.codex.jetbrains.terminal.CodexAccountProfile
import com.openai.codex.jetbrains.terminal.CodexReviewTerminalLauncher
import com.openai.codex.jetbrains.terminal.findSystemCodex
import com.openai.codex.jetbrains.terminal.lookupCodexAccountEmail
import com.openai.codex.jetbrains.terminal.lookupWithAccountRetry
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CompletableFuture
import javax.swing.Action

class OpenCodexTerminalAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val projectRoot = project.basePath?.let(Paths::get)
        if (projectRoot == null) {
            notify(project, "Open a local project, then try Codex again.")
            return
        }

        val launcher = project.getService(CodexReviewTerminalLauncher::class.java)
        if (launcher == null) {
            notify(project, "JetBrains Terminal is unavailable. Enable the bundled Terminal plugin, then try Codex again.")
            return
        }

        readAccountEmails(project, projectRoot, launcher)
    }

    private fun readAccountEmails(project: Project, projectRoot: Path, launcher: CodexReviewTerminalLauncher) {
        ProgressManager.getInstance().run(object : Task.Modal(project, "Reading Codex Account Emails", true) {
            private var configuredPath = ""
            private var systemExecutable: Path? = null
            private lateinit var selections: Map<CodexAccountProfile, AppServerSelection>
            private lateinit var results: Map<CodexAccountProfile, CodexAccountLookupResult>

            override fun run(indicator: ProgressIndicator) {
                val settings = service<AiCodeSettings>()
                configuredPath = settings.systemCodexPath
                selections = CodexAccountProfile.entries.associateWith { settings.appServerSelection(it) }
                if (selections.values.any { !it.requiresBundled }) {
                    systemExecutable = runCatching { findSystemCodex(configuredPath) }.getOrNull()
                }
                val executor = AppExecutorUtil.getAppExecutorService()
                val lookups = selections.mapValues { (profile, selection) ->
                    val executable = if (selection.requiresBundled) BundledCodexLaunch.composer() else systemExecutable
                    CompletableFuture.supplyAsync({
                        if (executable == null) {
                            when {
                                !selection.requiresBundled -> CodexAccountLookupResult.Status.STARTUP_FAILED
                                BundledCodexLaunch.systemOnly -> CodexAccountLookupResult.Status.MANAGED_READS_UNSUPPORTED
                                else -> CodexAccountLookupResult.Status.BUNDLED_REQUIRED
                            }
                        } else {
                            lookupWithAccountRetry { lookupCodexAccountEmail(projectRoot, profile, indicator, executable) }
                        }
                    }, executor)
                }
                results = lookups.mapValues { (_, lookup) -> awaitWithCheckCanceled(lookup, indicator) }
            }

            override fun onSuccess() {
                if (project.isDisposed) return
                val executable = systemExecutable
                val ordinary = selections.filterValues { !it.requiresBundled }.keys
                val bundled = selections.filterValues { it.requiresBundled }.keys
                val ordinaryUnavailable = ordinary.isNotEmpty() && (executable == null || ordinary.all {
                    results[it] in setOf(CodexAccountLookupResult.Status.STARTUP_FAILED,
                        CodexAccountLookupResult.Status.STARTUP_TIMEOUT, CodexAccountLookupResult.Status.TRANSPORT_FAILED)
                })
                val path = executable?.toString() ?: configuredPath
                val installationMessage = when {
                    !ordinaryUnavailable -> null
                    path.isBlank() -> "Install Codex CLI and reopen AI Code."
                    else -> "Could not start Codex CLI at ${StringUtil.escapeXmlEntities(path)}. Check the executable and its version."
                }
                val profiles = CodexAccountProfile.entries.filter { !ordinaryUnavailable || it in bundled }
                if (profiles.isEmpty() && installationMessage != null) {
                    InstallationDialog(project, installationMessage).show()
                    return
                }
                val labels = accountChooserLabels(results)
                val dialog = AccountChooserDialog(project, profiles.map { labels[it.ordinal] }, installationMessage)
                dialog.show()
                val profile = profiles.getOrNull(dialog.exitCode - DialogWrapper.NEXT_USER_EXIT_CODE) ?: return
                val accountEmail = (results.getValue(profile) as? CodexAccountLookupResult.Email)?.displayText
                runCatching { launcher.open(projectRoot, profile, accountEmail, executable) }.onFailure {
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
    project: Project,
    private val labels: List<String>,
    private val installationMessage: String?,
) : DialogWrapper(project) {
    init {
        title = "Open $AI_CODE_NAME"
        init()
    }

    override fun createCenterPanel() = JBLabel(installationMessage ?: "Choose the Codex account for the new tab.")

    override fun createActions(): Array<Action> {
        val profiles = labels.mapIndexed { index, label ->
            val actionText = label.replace("&", "&&").replace("_", "__")
            DialogWrapperExitAction(actionText, NEXT_USER_EXIT_CODE + index)
        }
        profiles.first().putValue(DEFAULT_ACTION, true)
        val help = installationMessage?.let {
            object : DialogWrapperAction("How to install Codex CLI") {
                override fun doAction(e: java.awt.event.ActionEvent) { BrowserUtil.browse(CODEX_CLI_INSTALLATION) }
            }
        }
        return (profiles + listOfNotNull(help) + cancelAction).toTypedArray()
    }
}

internal fun accountChooserLabels(results: Map<CodexAccountProfile, CodexAccountLookupResult>): List<String> =
    CodexAccountProfile.entries.map { profile -> "${profile.displayName} · ${results.getValue(profile).displayText}" }
