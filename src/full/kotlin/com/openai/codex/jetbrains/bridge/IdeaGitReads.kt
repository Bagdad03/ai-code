package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.JsonObject
import java.nio.file.Path

internal class IdeaGitReads(root: Path) {
    private val git = GitStatusRead(root)
    private val gitLab = GitLabRead(tokenForHost = GitLabCredentials::token, workspaceRoot = root)

    fun read(tool: String, args: JsonObject, isPending: () -> Boolean): GitReadResult = when (tool) {
        GIT_STATUS_TOOL -> git.status(isPending)
        GITLAB_RESOLVE_TOOL -> resolveGitLab(args, isPending)
        GITLAB_READ_TOOL -> GitLabTarget.parseResolved(args)?.let { gitLab.read(it, isPending) }
            ?: GitReadResult(false, "The GitLab target is invalid.")
        else -> GitReadResult(false, "Unknown Git or GitLab read operation.")
    }

    private fun resolveGitLab(args: JsonObject, isPending: () -> Boolean): GitReadResult {
        if ("mrUrl" in args) {
            val target = args.stringAt("mrUrl")?.let(GitLabTarget::fromMergeRequestUrl)
                ?: return GitReadResult(false, "Use a GitLab HTTPS merge request link with a project and merge request number.")
            return GitReadResult(true, target.toJson().toString())
        }
        val (branch, remote) = git.branchRemote(isPending)
            ?: return GitReadResult(false, "Could not identify the current branch and its Git remote. Provide a GitLab merge request link.")
        val target = GitLabTarget.fromRemote(remote, branch)
            ?: return GitReadResult(false, "The Git remote cannot be used to identify a GitLab project. Provide a GitLab merge request link.")
        return GitReadResult(true, target.toJson().toString())
    }
}
