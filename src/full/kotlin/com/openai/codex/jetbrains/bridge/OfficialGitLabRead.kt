package com.openai.codex.jetbrains.bridge

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.openai.codex.jetbrains.settings.SystemGitLabSettings
import com.openai.codex.jetbrains.terminal.CodexAccountProfile
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal class OfficialGitLabRead(
    private val resolve: (String?, () -> Boolean) -> GitLabTarget?,
    private val settings: SystemGitLabSettings,
    private val profile: CodexAccountProfile,
    private val presenter: HttpsReadPresenter,
    private val firstReadPresenter: HttpsReadPresenter,
    private val fetch: (GitLabTarget, () -> Boolean) -> GitReadResult,
    private val projectActive: () -> Boolean = { true },
) {
    private val confirming = AtomicBoolean()

    fun read(
        url: String?,
        mode: CodexMode,
        commitApproval: (() -> Boolean) -> Boolean,
        turnActive: () -> Boolean,
    ): GitReadResult {
        val reader = Thread.currentThread()
        val active = { !reader.isInterrupted && projectActive() && turnActive() }
        if (!active()) return cancelled()
        val target = resolve(url, active)
        if (!active()) return cancelled()
        if (target == null) {
            return GitReadResult(false, if (url == null) {
                "Could not identify the current Git branch and remote. Provide a GitLab HTTPS merge request link."
            } else "Use a GitLab HTTPS merge request link with a project and merge request number.")
        }
        val host = target.host
        val pending = { active() && settings.allows(profile, host) }
        return try {
            var approvedForRequest = false
            if (!settings.allows(profile, host)) {
                if (!settings.beginHostApproval(profile, host)) {
                    return if (active()) GitReadResult(false, "GitLab access confirmation for $host is already open in IDEA.")
                    else cancelled()
                }
                try {
                    if (!settings.allows(profile, host)) {
                        rejection(firstReadPresenter, target.url, active)?.let { return it }
                        if (!commitApproval {
                                !reader.isInterrupted && projectActive() && settings.rememberHost(profile, host)
                            }
                        ) return cancelled()
                        approvedForRequest = true
                    }
                } finally {
                    settings.endHostApproval(profile, host)
                }
            }
            if (!approvedForRequest && mode != CodexMode.AUTO) {
                rejection(presenter, target.url, pending)?.let { return it }
            }
            if (!pending()) return cancelled()
            val result = fetch(target, pending)
            if (pending()) result else cancelled()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            cancelled()
        }
    }

    fun dismissInactive() {
        presenter.dismissInactive()
        firstReadPresenter.dismissInactive()
    }

    private fun rejection(presenter: HttpsReadPresenter, url: String, pending: () -> Boolean): GitReadResult? {
        if (!pending()) return cancelled()
        if (confirm(presenter, url, pending)) return null
        return if (pending()) GitReadResult(false, "GitLab reading was declined in IDEA.") else cancelled()
    }

    private fun confirm(presenter: HttpsReadPresenter, url: String, pending: () -> Boolean): Boolean {
        if (!confirming.compareAndSet(false, true)) return false
        val answer = CompletableFuture<Boolean>()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
        val awaiting = { !answer.isDone && pending() && System.nanoTime() < deadline }
        return try {
            presenter.present(url, awaiting, answer::complete)
            while (awaiting()) {
                try {
                    return answer.get(100, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    continue
                }
            }
            answer.getNow(false) && pending()
        } finally {
            answer.complete(false)
            confirming.set(false)
            presenter.dismissInactive()
        }
    }

    private fun cancelled() = GitReadResult(false, "GitLab reading was cancelled.")

    companion object {
        fun create(
            project: Project,
            root: Path,
            tabName: String,
            profile: CodexAccountProfile,
        ): OfficialGitLabRead {
            val settings = project.service<SystemGitLabSettings>()
            val git = GitStatusRead(root)
            val glab = GlabGitLabRead(root)
            return OfficialGitLabRead(
                resolve = { url, pending ->
                    if (url != null) GitLabTarget.fromMergeRequestUrl(url)
                    else git.branchRemote(pending)?.let { (branch, remote) -> GitLabTarget.fromRemote(remote, branch) }
                },
                settings = settings,
                profile = profile,
                presenter = JetBrainsHttpsReadPresenter(project, tabName, gitLab = true),
                firstReadPresenter = JetBrainsHttpsReadPresenter(project, tabName, gitLab = true, firstGitLabReadProfile = profile),
                fetch = glab::read,
                projectActive = { !project.isDisposed },
            )
        }
    }
}
