// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.bridge

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffDialogHints
import com.intellij.diff.DiffManagerEx
import com.intellij.diff.DiffRequestFactory
import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.diff.editor.ChainDiffVirtualFile
import com.intellij.diff.editor.DiffEditorTabFilesManager
import com.intellij.diff.merge.MergeRequest
import com.intellij.diff.merge.MergeRequestProducer
import com.intellij.diff.merge.MergeResult
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.DiffUserDataKeysEx
import com.intellij.diff.util.Side
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.InputValidator
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.WindowWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolder
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import java.awt.FlowLayout
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.swing.JButton
import javax.swing.JPanel

/** Opens a built-in Diff editor tab rather than embedding a diff panel in a dialog. */
internal class JetBrainsOpenDiffPresenter(
    private val project: Project,
    private val allowFeedback: Boolean = false,
) : OpenDiffPresenter {
    // UI state is accessed only from the event dispatch thread.
    private val reviews = mutableMapOf<OpenDiffRequest, EditorTabOpenDiffReview>()
    private val merges = mutableMapOf<OpenDiffRequest, WindowWrapper>()

    override fun present(proposal: PreparedOpenDiff, complete: (OpenDiffCompletion) -> Unit) = present(proposal, { true }, complete)

    override fun present(proposal: PreparedOpenDiff, isActive: () -> Boolean, complete: (OpenDiffCompletion) -> Unit) {
        ApplicationManager.getApplication().invokeLater {
            if (!isActive()) return@invokeLater
            if (project.isDisposed) {
                complete(OpenDiffCompletion.Reject)
                return@invokeLater
            }
            runCatching {
                val review = EditorTabOpenDiffReview(project, proposal, allowFeedback, complete) { reviews.remove(proposal.request) }
                reviews[proposal.request] = review
                review.show()
            }.onFailure { complete(OpenDiffCompletion.Reject) }
        }
    }

    override fun merge(conflict: OpenDiffConflict, isActive: () -> Boolean, complete: (String?) -> Unit) {
        ApplicationManager.getApplication().invokeLater {
            if (!isActive()) return@invokeLater
            if (project.isDisposed) {
                complete(null)
                return@invokeLater
            }
            val proposal = conflict.proposal
            val path = proposal.target.toString()
            val fileType = FileTypeManager.getInstance().getFileTypeByFileName(proposal.target.fileName.toString())
            runCatching {
                val scratch = DiffContentFactory.getInstance().createEditable(project, conflict.live.content, fileType).document
                val request = DiffRequestFactory.getInstance().createMergeRequest(
                    project,
                    fileType,
                    scratch,
                    listOf(conflict.live.content, proposal.reviewBase, conflict.reviewerContent),
                    "[Codex] Resolve conflicts in $path",
                    listOf("Live file", "Merge result", "Reviewed proposal"),
                ) { result ->
                    merges.remove(proposal.request)
                    complete(if (result == MergeResult.CANCEL) null else scratch.text)
                }
                val producer = object : MergeRequestProducer {
                    override fun getName(): String = path

                    override fun process(context: UserDataHolder, indicator: ProgressIndicator): MergeRequest = request
                }
                val hints = DiffDialogHints(WindowWrapper.Mode.NON_MODAL, null) { window -> merges[proposal.request] = window }
                DiffManagerEx.getInstance().showMergeBuiltin(project, producer, hints)
            }.onFailure { complete(null) }
        }
    }

    override fun dismiss(request: OpenDiffRequest) {
        ApplicationManager.getApplication().invokeLater({
            reviews.remove(request)?.reject()
            merges.remove(request)?.close()
        }, ModalityState.any())
    }

    override fun close() {
        ApplicationManager.getApplication().invokeLater({
            val openReviews = reviews.values.toList()
            val openMerges = merges.values.toList()
            reviews.clear()
            merges.clear()
            openReviews.forEach(EditorTabOpenDiffReview::reject)
            openMerges.forEach(WindowWrapper::close)
        }, ModalityState.any())
    }
}

/** Small pure state seam: closing/reopening transitions cannot produce two decisions. */
internal class EditorTabReviewLifecycle {
    private var decided = false

    fun editorOpened(): Boolean = !decided

    fun editorClosed(): Boolean = !decided

    fun decide(): Boolean {
        if (decided) return false
        decided = true
        return true
    }
}

internal fun codexDiffEditorTabTitle(proposal: PreparedOpenDiff): String =
    "[Codex] ${proposal.target.fileName}"

/** Deliberately excludes the generic DiffManager/dialog route. */
internal enum class OpenDiffPresentationRoute { BUILTIN_EDITOR_TAB }

internal fun openDiffPresentationRoute(): OpenDiffPresentationRoute = OpenDiffPresentationRoute.BUILTIN_EDITOR_TAB

private class EditorTabOpenDiffReview(
    private val project: Project,
    private val proposal: PreparedOpenDiff,
    private val allowFeedback: Boolean,
    private val complete: (OpenDiffCompletion) -> Unit,
    private val finished: () -> Unit,
) {
    private val lifecycle = EditorTabReviewLifecycle()
    private val disposable: Disposable = Disposer.newDisposable("Codex openDiff editor tab")
    private val sourceFile = LocalFileSystem.getInstance().findFileByNioFile(proposal.source)
    private val proposedContent = DiffContentFactory.getInstance().createEditable(
        project,
        proposal.proposedContent,
        FileTypeManager.getInstance().getFileTypeByFileName(proposal.target.fileName.toString()),
    )
    private val request = openDiffRequest(project, proposal, proposedContent.document)
    private val chain = SimpleDiffRequestChain(request)
    private val reviewFile = ChainDiffVirtualFile(chain, codexDiffEditorTabTitle(proposal))
    private var closeFuture: ScheduledFuture<*>? = null

    init {
        installActions()
        project.messageBus.connect(disposable).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun fileOpened(source: FileEditorManager, file: VirtualFile) {
                    val opened = file as? ChainDiffVirtualFile ?: return
                    if (opened.chain !== chain || !lifecycle.editorOpened()) return
                    closeFuture?.cancel(false)
                    closeFuture = null
                }

                override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                    val closed = file as? ChainDiffVirtualFile ?: return
                    if (closed.chain !== chain || !lifecycle.editorClosed()) return
                    scheduleCloseAsReject()
                }
            },
        )
    }

    fun show() {
        runCatching {
            when (openDiffPresentationRoute()) {
                OpenDiffPresentationRoute.BUILTIN_EDITOR_TAB ->
                    DiffEditorTabFilesManager.getInstance(project).showDiffFile(reviewFile, true)
            }
        }
            .onFailure { decide(OpenDiffCompletion.Reject) }
    }

    fun reject() = decide(OpenDiffCompletion.Reject)

    private fun installActions() {
        val reject = object : AnAction("Reject") {
            override fun actionPerformed(event: AnActionEvent) = decide(OpenDiffCompletion.Reject)
        }
        val apply = object : AnAction("Apply") {
            override fun actionPerformed(event: AnActionEvent) = decide(OpenDiffCompletion.Apply(proposedContent.document.text))
        }
        val feedback = if (allowFeedback) object : AnAction("Reject with feedback…") {
            override fun actionPerformed(event: AnActionEvent) = rejectWithFeedback()
        } else null
        request.putUserData(DiffUserDataKeysEx.CONTEXT_ACTIONS, listOfNotNull(reject, feedback, apply))

        val panel = JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
            add(JButton("Reject").apply { addActionListener { decide(OpenDiffCompletion.Reject) } })
            if (allowFeedback) add(JButton("Reject with feedback…").apply { addActionListener { rejectWithFeedback() } })
            add(JButton("Apply").apply { addActionListener { decide(OpenDiffCompletion.Apply(proposedContent.document.text)) } })
        }
        chain.putUserData(DiffUserDataKeysEx.BOTTOM_PANEL, panel)
    }

    private fun rejectWithFeedback() {
        val validator = object : InputValidator {
            override fun checkInput(inputString: String): Boolean =
                inputString.trim().length in 1..MAX_FILE_CHANGE_FEEDBACK_LENGTH

            override fun canClose(inputString: String): Boolean = checkInput(inputString)
        }
        val comment = Messages.showMultilineInputDialog(
            project, "Tell Codex what should change.", "Reject with Feedback", "", null, validator,
        ) ?: return
        decide(OpenDiffCompletion.RejectWithFeedback(comment.trim()))
    }

    private fun scheduleCloseAsReject() {
        closeFuture?.cancel(false)
        closeFuture = AppExecutorUtil.getAppScheduledExecutorService().schedule({
            ApplicationManager.getApplication().invokeLater { decide(OpenDiffCompletion.Reject) }
        }, CLOSE_REJECT_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    private fun decide(completion: OpenDiffCompletion) {
        if (!lifecycle.decide()) return
        closeFuture?.cancel(false)
        Disposer.dispose(disposable)
        try {
            complete(completion)
        } finally {
            closeExactReviewAndRestoreSource()
            finished()
        }
    }

    private fun closeExactReviewAndRestoreSource() {
        if (project.isDisposed) return
        val manager = FileEditorManager.getInstance(project)
        reviewFile.takeIf(manager::isFileOpen)?.let(manager::closeFile)
        val origin = sourceFile?.takeIf(VirtualFile::isValid)
            ?: LocalFileSystem.getInstance().findFileByNioFile(proposal.target)?.takeIf(VirtualFile::isValid)
        origin?.let { manager.openFile(it, true) }
    }

    private companion object {
        const val CLOSE_REJECT_DELAY_MS = 600L
    }
}

/** Keep the reviewed base fixed, even when the actual file changes while this editor is open. */
internal fun openDiffRequest(
    project: Project,
    proposal: PreparedOpenDiff,
    proposedDocument: Document,
): SimpleDiffRequest {
    val factory = DiffContentFactory.getInstance()
    val canonical = proposal.target.toString()
    val fileType = FileTypeManager.getInstance().getFileTypeByFileName(proposal.target.fileName.toString())
    val original = factory.create(project, proposal.reviewBase, fileType)
    val baseTitle = when {
        proposal.request.operation == OpenDiffOperation.ADD -> "New file: $canonical"
        proposal.reviewBase != proposal.currentContent -> "Proposal base: $canonical"
        else -> "Original: $canonical"
    }
    val request = SimpleDiffRequest(
        "[Codex] $canonical",
        original,
        factory.create(project, proposedDocument, fileType),
        baseTitle,
        "Proposed",
    )
    request.putUserData(DiffUserDataKeys.FORCE_READ_ONLY_CONTENTS, booleanArrayOf(true, false))
    request.putUserData(DiffUserDataKeys.PREFERRED_FOCUS_SIDE, Side.RIGHT)
    request.putUserData(DiffUserDataKeysEx.FILE_NAME, codexDiffEditorTabTitle(proposal))
    return request
}

internal class JetBrainsOpenDiffSnapshots : OpenDiffSnapshotStore {
    override fun read(path: Path): String? = readSnapshot(path)?.content

    override fun hasUnsavedDocument(path: Path): Boolean = withUnsavedDocument(path) { _, _ -> true } == true

    override fun readSnapshot(path: Path): OpenDiffSourceSnapshot? {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java)
        val disk = readOpenDiffDisk(path) ?: return null
        return withUnsavedDocument(path) { file, document ->
            val backingFileChanged = file.timeStamp != attributes.lastModifiedTime().toMillis() ||
                file.length != attributes.size() || decodeOpenDiffDisk(file.contentsToByteArray(false)) != disk
            disk.copy(content = document.text, unsaved = true, backingFileChanged = backingFileChanged)
        } ?: disk
    }

    private fun <T> withUnsavedDocument(path: Path, action: (VirtualFile, Document) -> T): T? =
        ReadAction.computeBlocking<T?, RuntimeException> {
            val file = LocalFileSystem.getInstance().findFileByNioFile(path) ?: return@computeBlocking null
            val manager = FileDocumentManager.getInstance()
            val document = manager.getCachedDocument(file) ?: return@computeBlocking null
            if (manager.isDocumentUnsaved(document)) action(file, document) else null
        }
}

internal class OpenDiffCreateRequestor(val project: Project, val path: Path)

/** Uses write commands and VFS/document APIs so Local History and open editors stay consistent. */
internal class JetBrainsOpenDiffWriter(
    private val project: Project,
) : OpenDiffWriter {
    override fun apply(proposal: PreparedOpenDiff, reviewerContent: String): Boolean =
        applyChecked(proposal, reviewerContent) { action -> action() }

    override fun applyChecked(
        proposal: PreparedOpenDiff,
        reviewerContent: String,
        commit: (() -> Boolean) -> Boolean,
    ): Boolean = runCatching {
        if (project.isDisposed) return false
        val filesystem = LocalFileSystem.getInstance()
        val add = proposal.request.operation == OpenDiffOperation.ADD
        val path = if (add) nearestExistingOpenDiffParent(proposal.target) ?: return false else proposal.source
        val file = filesystem.refreshAndFindFileByNioFile(path) ?: return false
        var committed = false
        WriteCommandAction.runWriteCommandAction(project, Runnable {
            committed = commit mutation@{
                if (project.isDisposed || !file.isValid || !file.isWritable || file.toNioPath() != path) return@mutation false
                when (proposal.request.operation) {
                    OpenDiffOperation.UPDATE -> write(file, reviewerContent, proposal.sourceSnapshot)
                    OpenDiffOperation.ADD -> createUnder(file, path, proposal.target, reviewerContent)
                    else -> false
                }
            }
        })
        committed
    }.getOrDefault(false)

    private fun createUnder(ancestor: VirtualFile, ancestorPath: Path, target: Path, content: String): Boolean {
        var parent = ancestor
        var parentPath = ancestorPath
        val created = mutableListOf<Pair<VirtualFile, Path>>()
        var written = false
        try {
            while (parentPath != target.parent) {
                if (!parent.isDirectory || parentPath.toRealPath() != parentPath) return false
                val name = parentPath.relativize(target).getName(0).toString()
                parentPath = parentPath.resolve(name)
                if (!Files.notExists(parentPath, NOFOLLOW_LINKS)) return false
                parent = parent.createChildDirectory(this, name)
                created.add(parent to parentPath)
            }
            if (!parent.isDirectory || parentPath.toRealPath() != parentPath || !Files.notExists(target, NOFOLLOW_LINKS)) return false
            written = create(parent, target.fileName.toString(), content)
            return written
        } finally {
            if (!written) {
                for ((directory, path) in created.asReversed()) {
                    // Only remove empty directories created by this attempt. VFS deletion is recursive.
                    runCatching {
                        if (path.toRealPath() == path && Files.deleteIfExists(path)) directory.refresh(true, false)
                    }
                }
            }
        }
    }

    private fun create(parent: VirtualFile, name: String, content: String): Boolean {
        // Apply writes the file. The approved Git operation owns staging.
        val requestor = OpenDiffCreateRequestor(project, parent.toNioPath().resolve(name))
        val file = parent.createChildData(requestor, name)
        var written = false
        try {
            file.charset = StandardCharsets.UTF_8
            written = write(file, content, null)
            return written
        } finally {
            if (!written && file.isValid) file.delete(this)
        }
    }

    private fun write(file: VirtualFile, content: String, snapshot: OpenDiffSourceSnapshot?): Boolean {
        val manager = FileDocumentManager.getInstance()
        val document = manager.getDocument(file)?.takeIf(Document::isWritable) ?: return false
        val previous = document.text
        val wasUnsaved = manager.isDocumentUnsaved(document)
        if (snapshot != null && !wasUnsaved && previous == content) {
            return normalizeOpenDiffText(snapshot.diskContent) == content
        }
        var written = false
        try {
            snapshot?.diskFormat?.let { restoreOpenDiffDiskFormat(file, it) }
            document.setText(content)
            manager.saveDocumentAsIs(document)
            written = !manager.isDocumentUnsaved(document)
            return written
        } finally {
            if (!written && document.text != previous) {
                if (wasUnsaved) document.setText(previous) else manager.reloadFromDisk(document, project)
            }
        }
    }
}

internal fun restoreOpenDiffDiskFormat(file: VirtualFile, format: OpenDiffDiskFormat) {
    if (file.charset != format.charset) file.charset = format.charset
    val bom = format.bom.toByteArray()
    if (!file.bom.contentEquals(bom)) file.bom = bom.takeIf { it.isNotEmpty() }
    file.detectedLineSeparator = format.lineSeparator
}
