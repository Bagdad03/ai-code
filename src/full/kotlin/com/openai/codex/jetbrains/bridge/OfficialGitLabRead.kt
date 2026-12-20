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
    private val hostAllowed: (String) -> Boolean,
    private val presenter: HttpsReadPresenter,
    private val fetch: (GitLabTarget, () -> Boolean) -> GitReadResult,
) {
    private val confirming = AtomicBoolean()

    fun read(url: String?, mode: CodexMode, turnActive: () -> Boolean): GitReadResult {
        if (!turnActive()) return cancelled()
        val target = resolve(url, turnActive)
        if (!turnActive()) return cancelled()
        if (target == null) {
            return GitReadResult(false, if (url == null) {
                "Could not identify the current Git branch and remote. Provide a GitLab HTTPS merge request link."
            } else "Use a GitLab HTTPS merge request link with a project and merge request number.")
        }
        if (!hostAllowed(target.host)) {
            return GitReadResult(false, "Allow ${target.host} for this profile in IDEA Settings → Tools → AI Code → GitLab.")
        }
        val pending = { turnActive() && hostAllowed(target.host) }
        return try {
            if (mode != CodexMode.AUTO && !confirm(target.url, pending)) {
                if (pending()) GitReadResult(false, "GitLab reading was declined in IDEA.") else cancelled()
            } else if (pending()) {
                val result = fetch(target, pending)
                if (pending()) result else cancelled()
            } else cancelled()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            cancelled()
        }
    }

    fun dismissInactive() = presenter.dismissInactive()

    private fun confirm(url: String, pending: () -> Boolean): Boolean {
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
            presenter.dismissInactive()
            confirming.set(false)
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
                hostAllowed = { !project.isDisposed && settings.allows(profile, it) },
                presenter = JetBrainsHttpsReadPresenter(project, tabName, gitLab = true),
                fetch = glab::read,
            )
        }
    }
}
