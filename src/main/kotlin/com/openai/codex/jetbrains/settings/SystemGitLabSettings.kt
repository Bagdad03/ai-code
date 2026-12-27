package com.openai.codex.jetbrains.settings

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.Project
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.openai.codex.jetbrains.bridge.GitLabTarget
import com.openai.codex.jetbrains.terminal.CodexAccountProfile

@Service(Service.Level.PROJECT)
@State(name = "AiCodeSystemGitLab", storages = [
    Storage(StoragePathMacros.WORKSPACE_FILE, roamingType = RoamingType.DISABLED),
])
internal class SystemGitLabSettings : SimplePersistentStateComponent<SystemGitLabSettings.Settings>(Settings()) {
    class Settings : BaseState() {
        var primaryHosts by string()
        var secondaryHosts by string()
    }

    private val pendingHostApprovals = mutableSetOf<Pair<CodexAccountProfile, String>>()

    var primaryHosts: String
        @Synchronized get() = state.primaryHosts.orEmpty()
        @Synchronized set(value) { state.primaryHosts = value.trim().ifEmpty { null } }

    var secondaryHosts: String
        @Synchronized get() = state.secondaryHosts.orEmpty()
        @Synchronized set(value) { state.secondaryHosts = value.trim().ifEmpty { null } }

    @Synchronized
    fun allows(profile: CodexAccountProfile, host: String): Boolean =
        parseHosts(hosts(profile)).any { GitLabTarget.hostName(it) == host }

    @Synchronized
    fun beginHostApproval(profile: CodexAccountProfile, host: String): Boolean =
        pendingHostApprovals.add(profile to host)

    @Synchronized
    fun endHostApproval(profile: CodexAccountProfile, host: String) {
        pendingHostApprovals.remove(profile to host)
    }

    @Synchronized
    fun rememberHost(profile: CodexAccountProfile, host: String): Boolean {
        val name = GitLabTarget.hostName(host) ?: return false
        if (!allows(profile, name)) {
            val updated = (parseHosts(hosts(profile)) + name).joinToString(", ")
            when (profile) {
                CodexAccountProfile.PRIMARY -> primaryHosts = updated
                CodexAccountProfile.SECONDARY -> secondaryHosts = updated
            }
        }
        return true
    }

    private fun hosts(profile: CodexAccountProfile): String = when (profile) {
        CodexAccountProfile.PRIMARY -> primaryHosts
        CodexAccountProfile.SECONDARY -> secondaryHosts
    }

    companion object {
        fun parseHosts(value: String): List<String> = value.split(',', ' ', '\n', '\r', '\t').filter(String::isNotBlank)
    }
}

internal class SystemGitLabConfigurable(private val project: Project) : BoundConfigurable("GitLab") {
    override fun createPanel() = panel {
        val settings = project.service<SystemGitLabSettings>()
        row {
            comment("GitLab hosts allowed for System Codex in this project. Remove a hostname to revoke access.")
        }
        row("Primary account") {
            textField().bindText(settings::primaryHosts).validationOnApply {
                if (SystemGitLabSettings.parseHosts(it.text).all { host -> GitLabTarget.hostName(host) != null }) null
                else error("Enter GitLab hostnames without a scheme, port, or path.")
            }
        }
        row("Second account") {
            textField().bindText(settings::secondaryHosts).validationOnApply {
                if (SystemGitLabSettings.parseHosts(it.text).all { host -> GitLabTarget.hostName(host) != null }) null
                else error("Enter GitLab hostnames without a scheme, port, or path.")
            }
        }
        row {
            comment("AI Code asks before adding a host and uses your existing glab login. Auto reads allowed hosts directly. Other modes ask for each read.")
        }
    }
}
