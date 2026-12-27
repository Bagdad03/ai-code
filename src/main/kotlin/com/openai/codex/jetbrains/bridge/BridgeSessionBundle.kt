// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.bridge

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.ManagingFS
import com.intellij.util.concurrency.AppExecutorUtil
import com.openai.codex.jetbrains.terminal.CodexAccountProfile
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Narrow owner for the private capability files, loopback relay and one
 * supervised launch. Codex startup remains owned by the terminal shell.
 */
internal class BridgeSessionBundle private constructor(
    private val stateDirectory: Path,
    private val relayTokenFile: Path,
    private val appServerTokenFile: Path,
    private val relayFailureMarker: Path,
    private val launchScriptFile: Path,
    private val terminalCommand: String,
    private val relay: WebSocketRelay,
    private val editorSelection: Path?,
    private val terminalSelection: AtomicReference<String?>,
    private val nativeSelectionReferences: AtomicReference<NativeSelectionReferences?>,
    val canRestartAppServer: Boolean,
    val canTransferBundledDraft: Boolean,
) : Disposable {
    private val disposed = AtomicBoolean(false)

    fun launchCommand(): String = terminalCommand
    fun launchFinished(): Boolean = Files.notExists(stateDirectory)

    fun editorSelectionFile(): Path? = editorSelection

    fun ideaPromptRelay(): WebSocketRelay? = relay.takeIf { editorSelection == null && it.ideaPromptOffers != null }

    fun setTerminalSelection(selection: String?) { terminalSelection.set(selection) }
    fun enableNativeSelectionReferences(): NativeSelectionReferences =
        nativeSelectionReferences.updateAndGet { it ?: NativeSelectionReferences() }!!


    fun fallbackPromptOffers(): IdeaPromptOffers? = relay.ideaPromptOffers.takeIf { editorSelection != null }

    fun commandResponse(): CodexCommandResponse = relay.commandResponse

    fun subagentActivity(): SubagentActivity = relay.subagents

    fun restartAppServer(thread: String) = relay.restartAppServer(thread)

    fun captureBundledDraft(thread: String): BundledDraftTransfer = BundledDraftTransfer.request(stateDirectory, thread)

    fun cancelBundledDraftCapture() {
        runCatching { Files.deleteIfExists(stateDirectory.resolve(BundledDraftTransfer.REQUEST)) }
    }

    fun bundledDraftRestored(): Boolean = Files.isRegularFile(stateDirectory.resolve(BundledDraftTransfer.RESTORED))

    fun awaitBundledDraftRestore() =
        BundledDraftTransfer.awaitMarker(stateDirectory, BundledDraftTransfer.RESTORED, BundledDraftTransfer.RESTORE_FAILED)

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        relay.close()
        runCatching { Files.deleteIfExists(relayTokenFile) }
        runCatching { Files.deleteIfExists(appServerTokenFile) }
        runCatching { Files.deleteIfExists(stateDirectory.resolve(BridgeLaunchCommand.MCP_TOKEN_FILE)) }
        runCatching { Files.deleteIfExists(stateDirectory.resolve(BridgeLaunchCommand.RESTART_FILE)) }
        runCatching { Files.deleteIfExists(stateDirectory.resolve(BridgeLaunchCommand.STATUS_LINE_FILE)) }
        runCatching { Files.deleteIfExists(relayFailureMarker) }
        BundledCodexLaunch.tabStateFiles.forEach { runCatching { Files.deleteIfExists(stateDirectory.resolve(it)) } }
        BundledDraftTransfer.removeDraftDirectory(stateDirectory.resolve(BundledDraftTransfer.IMAGES))
        runCatching { Files.deleteIfExists(launchScriptFile) }
        runCatching { Files.deleteIfExists(stateDirectory.resolve("app-server.log")) }
        runCatching { Files.deleteIfExists(stateDirectory.resolve("app-server.err")) }
        runCatching { Files.deleteIfExists(stateDirectory) }
    }

    companion object {
        // The PowerShell launcher probes the CLI, generates its schema and starts App Server before TUI connects.
        private const val WINDOWS_SYSTEM_CLIENT_TIMEOUT_MILLIS = 120_000

        fun create(
            project: Project,
            root: Path,
            tabName: String,
            modes: CodexModeController,
            codexHome: Path?,
            profile: CodexAccountProfile,
            useSystemAppServer: Boolean,
            requireBundledComposer: Boolean = false,
            systemCodexExecutable: Path? = null,
            onStartup: ((Boolean) -> Unit)? = null,
            resumeThreadId: String? = null,
            restoreBundledDraftId: String? = null,
        ): BridgeSessionBundle {
            val composer = if (useSystemAppServer) null else BundledCodexLaunch.composer()
            check(!requireBundledComposer || composer != null) { "Managed reads require the bundled Codex executable." }
            check(restoreBundledDraftId == null || composer != null) { "The bundled Codex executable is required to restore the draft." }
            val ownerDirectory = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)
            codexHome?.takeIf { profile == CodexAccountProfile.SECONDARY }?.let { home ->
                Files.createDirectories(home)
                restrict(home, ownerDirectory)
            }
            val state = Files.createTempDirectory("codex-jetbrains-bridge-")
            val ideaPromptEnabled = useSystemAppServer
            val terminalSelection = AtomicReference<String?>()
            val nativeSelectionReferences = AtomicReference<NativeSelectionReferences?>()
            val relayToken = state.resolve("remote.token")
            val appServerToken = state.resolve("app-server.token")
            val relayFailureMarker = state.resolve("relay-failed")
            Files.writeString(relayToken, token())
            Files.writeString(appServerToken, token())
            restrict(state, ownerDirectory)
            restrict(relayToken, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
            restrict(appServerToken, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
            val gitReviews = ManualGitCoordinator(
                root,
                JetBrainsGitReviewPresenter(project, tabName),
                AppExecutorUtil.getAppExecutorService(),
                flushAppliedFile = { path ->
                    val file = checkNotNull(LocalFileSystem.getInstance().findFileByNioFile(path))
                    ManagingFS.getInstance().flushPendingUpdates(file)
                },
            )
            val snapshots = JetBrainsOpenDiffSnapshots()
            val validator = OpenDiffValidator(root, snapshots)
            val javaRename = project.getService(JavaRenameEngine::class.java)?.let {
                JetBrainsJavaRenameReview(project, root, validator, snapshots, it)
            }
            val openDiffs = OpenDiffCoordinator(
                validator,
                JetBrainsOpenDiffPresenter(project, allowFeedback = useSystemAppServer),
                JetBrainsOpenDiffWriter(project),
                gitReviews::rememberApplied,
                javaRename,
            )
            val appServerPort = freePort()
            val mcpTokenFile = state.resolve(BridgeLaunchCommand.MCP_TOKEN_FILE)
            val mcpToken = if (useSystemAppServer) token() else null
            var relayToClose: WebSocketRelay? = null
            try {
                mcpToken?.let {
                    Files.writeString(mcpTokenFile, it)
                    restrict(mcpTokenFile, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
                }
                val relay = WebSocketRelay(
                    appServerPort = appServerPort,
                    relayToken = Files.readString(relayToken),
                    appServerToken = Files.readString(appServerToken),
                    openDiffs = openDiffs,
                    gitReviews = gitReviews,
                    privateReads = bundledReadCallbacks(project, root, tabName, composer),
                    gitStatusRead = mcpToken?.let { GitStatusRead(root)::status },
                    gitStatusMcpToken = mcpToken,
                    gitLabRead = mcpToken?.let { OfficialGitLabRead.create(project, root, tabName, profile) },
                    fileChangePresenter = if (useSystemAppServer) {
                        JetBrainsFileChangeReviewPresenter(project, tabName, allowSessionApply = true)
                    } else null,
                    failureMarker = relayFailureMarker,
                    modeController = modes,
                    workspaceRoot = root,
                    projectRoot = project.basePath?.let(Path::of) ?: root,
                    terminalSelection = { thread, text ->
                        val references = nativeSelectionReferences.get()
                        if (references == null) terminalSelection.get() else references.takeForTurn(thread, text)
                    },
                    composerEnabled = composer != null,
                    ideaPromptEnabled = ideaPromptEnabled,
                    choosePlanMode = { isPending, complete -> choosePlanExecutionMode(project, tabName, isPending, complete) },
                    // The foreground shell consumes a pre-ready failure marker before
                    // its trap removes this directory. Tab disposal owns the
                    // remaining defensive cleanup path.
                    onClosed = {},
                    onStartup = onStartup,
                    resumeThreadId = resumeThreadId,
                    restartMarker = state.resolve(BridgeLaunchCommand.RESTART_FILE).takeIf { useSystemAppServer },
                    onReconnected = { onStartup?.invoke(true) },
                )
                relayToClose = relay
                val launch = BridgeLaunchCommand.install(
                    BridgeLaunchSpec(
                        relayEndpoint = relay.endpoint,
                        appServerEndpoint = "ws://127.0.0.1:$appServerPort",
                        relayTokenFile = relayToken,
                        appServerTokenFile = appServerToken,
                        relayFailureMarker = relayFailureMarker,
                        stateDirectory = state,
                        composerExecutable = composer,
                        codexHome = codexHome,
                        useSystemAppServer = useSystemAppServer,
                        systemCodexExecutable = systemCodexExecutable,
                        gitStatusMcpEndpoint = relay.gitStatusMcpEndpoint,
                        inheritAuthentication = profile == CodexAccountProfile.PRIMARY,
                        resumeThreadId = resumeThreadId,
                        restoreBundledDraftId = restoreBundledDraftId,
                    ),
                )
                val bundle = BridgeSessionBundle(
                    state,
                    relayToken,
                    appServerToken,
                    relayFailureMarker,
                    launch.scriptFile,
                    launch.terminalCommand,
                    relay,
                    BundledCodexLaunch.selectionFile(composer, state),
                    terminalSelection,
                    nativeSelectionReferences,
                    useSystemAppServer,
                    composer != null,
                )
                if (useSystemAppServer && SystemInfo.isWindows) {
                    relay.start(initialClientTimeoutMillis = WINDOWS_SYSTEM_CLIENT_TIMEOUT_MILLIS)
                } else {
                    relay.start()
                }
                return bundle
            } catch (error: Exception) {
                relayToClose?.close()
                listOf(relayToken, appServerToken, mcpTokenFile, state.resolve(BridgeLaunchCommand.STATUS_LINE_FILE),
                    state.resolve("launch.ps1"), state.resolve("launch.sh"), state)
                    .forEach { runCatching { Files.deleteIfExists(it) } }
                throw error
            }
        }

        private fun token(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
            ByteArray(32).also(SecureRandom()::nextBytes),
        )

        private fun choosePlanExecutionMode(
            project: Project,
            tabName: String,
            isPending: () -> Boolean,
            complete: (CodexMode?) -> Unit,
        ) {
            ApplicationManager.getApplication().invokeLater {
                if (!isPending()) return@invokeLater
                if (project.isDisposed) {
                    complete(null)
                    return@invokeLater
                }
                val modes = listOf(CodexMode.MANUAL, CodexMode.WORKSPACE, CodexMode.AUTO)
                val choice = Messages.showDialog(
                    project,
                    "Choose how to implement the approved plan.\n\n" +
                        "Manual: review editable changes before they are written.\n" +
                        "Auto edits: write inside the workspace and ask you about eligible escalations.\n" +
                        "Auto: write inside the workspace and route eligible escalations to Codex Auto-review.",
                    "Implement the Plan ($tabName)",
                    (modes.map(CodexMode::displayName) + "Cancel").toTypedArray(),
                    0,
                    Messages.getQuestionIcon(),
                )
                complete(modes.getOrNull(choice))
            }
        }

        private fun freePort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

        private fun restrict(path: Path, permissions: Set<PosixFilePermission>) {
            runCatching { Files.setPosixFilePermissions(path, permissions) }
        }
    }
}
