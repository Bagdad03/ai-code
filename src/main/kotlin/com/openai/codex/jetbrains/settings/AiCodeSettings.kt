package com.openai.codex.jetbrains.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.util.SystemInfo
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.messages.Topic
import com.openai.codex.jetbrains.bridge.BundledCodexLaunch
import com.openai.codex.jetbrains.terminal.CodexAccountProfile
import com.openai.codex.jetbrains.terminal.codexHome
import java.nio.file.Path

internal enum class AppServerSource { BUNDLED, SYSTEM }

internal fun interface QuotaVisibilityListener {
    fun visibilityChanged()
}

@Service(Service.Level.APP)
@State(name = "AiCodeSettings", storages = [Storage(value = "aiCode.xml", roamingType = RoamingType.DISABLED)])
internal class AiCodeSettings : SimplePersistentStateComponent<AiCodeSettings.Settings>(Settings()) {
    class Settings : BaseState() {
        var primaryManagedReads by property(false)
        var secondaryManagedReads by property(false)
        var systemCodexPath by string()
        var hideIdeaQuotas by property(false)
    }

    var systemCodexPath: String
        get() = state.systemCodexPath.orEmpty()
        set(value) {
            state.systemCodexPath = value.trim().ifEmpty { null }
        }

    var primaryManagedReads: Boolean
        get() = state.primaryManagedReads
        set(value) { state.primaryManagedReads = value }

    var secondaryManagedReads: Boolean
        get() = state.secondaryManagedReads
        set(value) { state.secondaryManagedReads = value }

    var hideIdeaQuotas: Boolean
        get() = state.hideIdeaQuotas
        set(value) {
            if (state.hideIdeaQuotas == value) return
            state.hideIdeaQuotas = value
            ApplicationManager.getApplication().messageBus.syncPublisher(QUOTA_VISIBILITY).visibilityChanged()
        }

    fun appServerSelection(
        profile: CodexAccountProfile,
        hostRequiresBundled: Boolean = hostRequiresBundledAppServer(),
        cachedCloudPolicy: () -> Boolean = { hasCachedManagedCloudPolicy(profile.codexHome()) },
    ): AppServerSelection {
        val managedReads = when (profile) {
            CodexAccountProfile.PRIMARY -> primaryManagedReads
            CodexAccountProfile.SECONDARY -> secondaryManagedReads
        }
        val requiresBundled = managedReads || hostRequiresBundled || cachedCloudPolicy()
        val source = if (requiresBundled) AppServerSource.BUNDLED else AppServerSource.SYSTEM
        return AppServerSelection(source, requiresBundled)
    }

    companion object {
        val QUOTA_VISIBILITY = Topic("AI Code quota visibility", QuotaVisibilityListener::class.java)
    }
}

internal class AiCodeConfigurable : BoundConfigurable("AI Code") {
    override fun createPanel() = panel {
        val settings = service<AiCodeSettings>()
        val systemOnly = BundledCodexLaunch.systemOnly
        group(if (systemOnly) "Profiles requiring managed HTTPS or GitLab" else "Require Bundled Codex for managed HTTPS and GitLab") {
            row { checkBox("Primary account").bindSelected(settings::primaryManagedReads) }
            row { checkBox("Second account").bindSelected(settings::secondaryManagedReads) }
            row {
                comment(if (systemOnly) "This Windows package blocks these profiles."
                    else "Select accounts with a managed cloud policy before their first use. Applies to new tabs.")
            }
        }
        row("System Codex executable") {
            textField().bindText(settings::systemCodexPath)
                .comment("Absolute path. Leave empty to use Codex on the IDE PATH.")
                .validationOnApply { field ->
                    val path = field.text.trim()
                    if (path.isEmpty() || runCatching { Path.of(path).isAbsolute }.getOrDefault(false)) null
                    else error("Enter an absolute path.")
                }
        }
        if (SystemInfo.isWindows) {
            row {
                checkBox("Hide quotas in the IDEA terminal footer").bindSelected(settings::hideIdeaQuotas)
                    .comment("Use /statusline in System Codex to show quotas with AI Code Clock and Quotas.")
            }
        }
    }
}
