package com.openai.codex.jetbrains.bridge

import com.intellij.openapi.application.PathManager
import com.intellij.util.system.CpuArch
import com.intellij.util.system.OS
import com.openai.codex.jetbrains.update.PluginUpdateArchive
import java.nio.file.Files
import java.nio.file.Path

internal object BundledCodexLaunch {
    const val EDITOR_SELECTION_FILE = "editor-selection.json"
    val systemOnly: Boolean by lazy {
        pluginJar()?.parent?.parent?.let(PluginUpdateArchive::isWindowsSystemCodex) == true
    }
    val tabStateFiles = listOf(
        EDITOR_SELECTION_FILE, BundledDraftTransfer.REQUEST, BundledDraftTransfer.RESTORED, BundledDraftTransfer.RESTORE_FAILED,
    )

    fun selectionFile(composer: Path?, state: Path): Path? = composer?.let { state.resolve(EDITOR_SELECTION_FILE) }

    fun posix(spec: BridgeLaunchSpec, quote: (String) -> String): ShellLaunchOverrides {
        val composer = spec.composerExecutable?.let { quote(it.toString()) }
        val editorSelection = quote(spec.stateDirectory.resolve(EDITOR_SELECTION_FILE).toString())
        val draftState = quote(spec.stateDirectory.toString())
        val restoreDraft = spec.restoreBundledDraftId?.let { "AI_CODE_DRAFT_RESTORE_ID=${quote(it)} " }.orEmpty()
        return ShellLaunchOverrides(
            server = composer,
            client = composer,
            serverEnvironment = composer?.let { "AI_CODE_MANAGED_HTTPS=1 " },
            resetEnvironment = "AI_CODE_MANAGED_HTTPS AI_CODE_DRAFT_STATE AI_CODE_DRAFT_RESTORE_ID",
            clientPrefix = composer?.let {
                "AI_CODE_EDITOR_SELECTION_FILE=$editorSelection AI_CODE_DRAFT_STATE=$draftState $restoreDraft"
            }.orEmpty(),
            prepareClient = composer?.let { "[ -x $it ] || chmod u+x $it || unavailable\n" }.orEmpty(),
        )
    }

    fun powerShell(spec: BridgeLaunchSpec, quote: (String) -> String): ShellLaunchOverrides {
        val composer = spec.composerExecutable?.let { quote(it.toString()) }
        val editorSelection = quote(spec.stateDirectory.resolve(EDITOR_SELECTION_FILE).toString())
        val draftState = quote(spec.stateDirectory.toString())
        val restoreDraft = spec.restoreBundledDraftId?.let { "${'$'}env:AI_CODE_DRAFT_RESTORE_ID = ${quote(it)}\n  " }.orEmpty()
        return ShellLaunchOverrides(
            server = composer?.let { "${'$'}serverPath = $it" },
            client = composer,
            serverEnvironment = composer?.let { "${'$'}env:AI_CODE_MANAGED_HTTPS = '1'\n  " },
            resetEnvironment = "Env:AI_CODE_MANAGED_HTTPS, Env:AI_CODE_DRAFT_STATE, Env:AI_CODE_DRAFT_RESTORE_ID",
            clientPrefix = composer?.let {
                "${'$'}env:AI_CODE_EDITOR_SELECTION_FILE = $editorSelection\n  " +
                    "${'$'}env:AI_CODE_DRAFT_STATE = $draftState\n  $restoreDraft"
            }.orEmpty(),
            cleanupClient = "Remove-Item Env:AI_CODE_EDITOR_SELECTION_FILE, Env:AI_CODE_DRAFT_STATE, Env:AI_CODE_DRAFT_RESTORE_ID -ErrorAction SilentlyContinue\n  ",
        )
    }

    const val UNAVAILABLE =
        "Codex mode controls are unavailable. Install a compatible Codex CLI and reopen the Codex terminal in IntelliJ."

    fun composer(): Path? {
        if (systemOnly) return null
        val jar = pluginJar() ?: return null
        val os = OS.fromString(System.getProperty("os.name"))
        val arch = CpuArch.fromString(System.getProperty("os.arch"))
        return BundledCodexUpdates.executable ?: bundledComposerPath(jar, os, arch)
    }

    private fun pluginJar(): Path? = PathManager.getJarPathForClass(BundledCodexLaunch::class.java)?.let(Path::of)

    internal fun bundledComposerPath(jar: Path, os: OS, arch: CpuArch): Path? {
        val location = when (os to arch) {
            OS.Windows to CpuArch.X86_64 -> "windows-x86_64/codex.exe"
            OS.Linux to CpuArch.X86_64 -> "linux-x86_64/codex"
            OS.macOS to CpuArch.ARM64 -> "mac-arm64/codex"
            else -> return null
        }
        return jar.parent?.parent?.resolve("native")?.resolve(location)?.takeIf { Files.isRegularFile(it) }
    }
}
