package com.openai.codex.jetbrains.bridge

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.Side
import com.intellij.modcommand.ModUpdateFileText
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.ManagingFS
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.concurrency.AppExecutorUtil
import java.awt.Dimension
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import javax.swing.JComponent
import javax.swing.JSplitPane
import javax.swing.ListSelectionModel

internal interface JavaRenameEngine {
    fun prepare(file: VirtualFile, newFileName: String): List<ModUpdateFileText>
    fun validateDeclaration(fileName: String, text: String): Boolean
}

internal interface JavaRenameReview {
    fun review(
        request: OpenDiffRequest,
        isActive: () -> Boolean,
        commit: (() -> Boolean) -> Boolean,
        complete: (Boolean, String) -> Unit,
    )

    fun dismiss(request: OpenDiffRequest)
}

internal class JavaRenameProblem(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)
internal fun renameProblem(message: String): Nothing = throw JavaRenameProblem(message)

internal data class JavaRenameFile(
    val file: VirtualFile,
    val path: Path,
    val snapshot: OpenDiffSourceSnapshot,
    val proposed: String,
)

internal data class JavaRenamePlan(
    val source: Path,
    val target: Path,
    val files: List<JavaRenameFile>,
    val psiStamp: Long,
)

internal class JetBrainsJavaRenameReview(
    private val project: Project,
    private val root: Path,
    private val validator: OpenDiffValidator,
    private val snapshots: OpenDiffSnapshotStore,
    private val engine: JavaRenameEngine,
) : JavaRenameReview {
    // Access only from the event dispatch thread.
    private val dialogs = mutableMapOf<OpenDiffRequest, JavaRenameDialog>()

    override fun review(
        request: OpenDiffRequest,
        isActive: () -> Boolean,
        commit: (() -> Boolean) -> Boolean,
        complete: (Boolean, String) -> Unit,
    ) {
        compute(request, isActive) { result ->
            val plan = result.getOrElse {
                complete(false, it.renameMessage())
                return@compute
            }
            runCatching {
                val dialog = JavaRenameDialog(project, root.toRealPath(), plan) { edited ->
                    dialogs.remove(request)
                    if (!isActive()) return@JavaRenameDialog
                    if (edited == null) complete(false, "Reviewer rejected the Java rename.")
                    else apply(request, plan, edited, isActive, commit, complete)
                }
                dialogs[request] = dialog
                dialog.show()
            }.onFailure {
                dialogs.remove(request)?.close(DialogWrapper.CANCEL_EXIT_CODE)
                complete(false, "IDEA could not open the editable rename preview.")
            }
        }
    }

    override fun dismiss(request: OpenDiffRequest) {
        ApplicationManager.getApplication().invokeLater({
            dialogs.remove(request)?.doCancelAction()
        }, ModalityState.any())
    }

    private fun compute(
        request: OpenDiffRequest,
        isActive: () -> Boolean,
        done: (Result<JavaRenamePlan>) -> Unit,
    ) {
        ReadAction.nonBlocking<Result<JavaRenamePlan>> {
            try {
                Result.success(prepare(request))
            } catch (cancelled: ProcessCanceledException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
        }.inSmartMode(project)
            .withDocumentsCommitted(project)
            .expireWith(project)
            .expireWhen { !isActive() }
            .finishOnUiThread(ModalityState.defaultModalityState()) { if (isActive()) done(it) }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    internal fun prepare(request: OpenDiffRequest): JavaRenamePlan {
        val (source, target) = paths(request)
        val vfs = LocalFileSystem.getInstance().findFileByNioFile(source)
            ?: renameProblem("IDEA cannot find the original Java file. Open it in the project first.")
        val sourceSnapshot = read(source)
        val preimage = normalizeOpenDiffText(request.preimage)
        val live = normalizeOpenDiffText(sourceSnapshot.content)
        if (preimage != live && !(sourceSnapshot.diskFormat?.bom?.isNotEmpty() == true && preimage.removePrefix("\uFEFF") == live)) {
            renameProblem("The original Java file differs from the preimage. Reload it before requesting a rename.")
        }
        val root = root.toRealPath()
        val changes = engine.prepare(vfs, target.fileName.toString()).map { change ->
            val path = change.file().toNioPath()
            val canonical = validator.resolve(path.toString(), OpenDiffOperation.UPDATE)
            if (canonical != path || !path.startsWith(root) || !change.file().isWritable) {
                renameProblem("An affected file is outside the project or cannot be written: $path")
            }
            val snapshot = if (path == source) sourceSnapshot else read(path)
            if (normalizeOpenDiffText(snapshot.content) != normalizeOpenDiffText(change.oldText())) {
                renameProblem("IDEA and disk disagree about $path. Reload the file before reviewing the rename.")
            }
            JavaRenameFile(change.file(), path, snapshot, normalizeOpenDiffText(change.newText()))
        }.sortedWith(compareBy({ it.path != source }, { it.path.toString() }))
        if (changes.firstOrNull()?.path != source || changes.map { it.path }.toSet().size != changes.size) {
            renameProblem("IDEA did not produce one complete preview for the class and its usages.")
        }
        return JavaRenamePlan(source, target, changes, modificationCount())
    }

    private fun paths(request: OpenDiffRequest): Pair<Path, Path> {
        val source = validator.resolve(request.oldPath, OpenDiffOperation.UPDATE)
            ?: renameProblem("The original Java file no longer exists.")
        val target = validator.resolve(request.newPath, OpenDiffOperation.ADD)
            ?: renameProblem("The new file already exists or its path is invalid.")
        if (source.parent != target.parent || !source.startsWith(root.toRealPath()) ||
            !source.fileName.toString().endsWith(".java") || !target.fileName.toString().endsWith(".java")
        ) renameProblem("Choose two Java file names in the same project directory.")
        return source to target
    }

    private fun read(path: Path): OpenDiffSourceSnapshot {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) renameProblem("The file changed or is unavailable: $path")
        return snapshots.readSnapshot(path)?.takeUnless(OpenDiffSourceSnapshot::backingFileChanged)
            ?: renameProblem("The file has an unresolved disk change or unsupported encoding: $path")
    }

    private fun apply(
        request: OpenDiffRequest,
        plan: JavaRenamePlan,
        edited: Map<Path, String>,
        isActive: () -> Boolean,
        commit: (() -> Boolean) -> Boolean,
        complete: (Boolean, String) -> Unit,
    ) {
        // Repeat semantic discovery in case a new usage was added outside the preview.
        compute(request, isActive) { result ->
            val latest = result.getOrElse {
                showConflict(it.renameMessage(), complete)
                return@compute
            }
            if (latest.copy(psiStamp = plan.psiStamp) != plan) {
                val oldFiles = plan.files.associateBy(JavaRenameFile::path)
                val newFiles = latest.files.associateBy(JavaRenameFile::path)
                val changed = (oldFiles.keys + newFiles.keys).filter { oldFiles[it] != newFiles[it] }
                showConflict("The rename preview is stale. Review the current files again.\n\n${changed.joinToString("\n")}", complete)
                return@compute
            }
            try {
                val applied = applyChecked(request, latest, edited, commit)
                if (applied) complete(true, "Renamed ${plan.source.fileName} to ${plan.target.fileName} and applied ${plan.files.size} reviewed file(s).")
            } catch (error: Exception) {
                showConflict(error.renameMessage(), complete)
            }
        }
    }

    internal fun applyChecked(
        request: OpenDiffRequest,
        plan: JavaRenamePlan,
        edited: Map<Path, String>,
        commit: (() -> Boolean) -> Boolean,
    ): Boolean {
        val commandName = "Rename Java Class in AI Code"
        val manager = FileDocumentManager.getInstance()
        val source = plan.files.first().file
        val sourceDirectory = source.parent ?: renameProblem("The original Java file has no parent directory.")
        val editorState = captureEditorState(source)
        val touched = mutableListOf<Pair<RenameBackup, String>>()
        var applied = false
        WriteCommandAction.runWriteCommandAction(project, commandName, null, Runnable {
            applied = commit {
                if (modificationCount() != plan.psiStamp || paths(request) != (plan.source to plan.target)) {
                    renameProblem("The project changed after the rename was checked. Review the rename again.")
                }
                if (edited.keys != plan.files.map(JavaRenameFile::path).toSet() || edited.values.any { !isOpenDiffText(it) } ||
                    !engine.validateDeclaration(plan.target.fileName.toString(), edited.getValue(plan.source))) {
                    renameProblem("The edited class declaration or constructors do not match the new Java file name.")
                }
                val backups = plan.files.map { change ->
                    if (!change.file.isValid || !change.file.isWritable || change.file.toNioPath() != change.path ||
                        validator.resolve(change.path.toString(), OpenDiffOperation.UPDATE) != change.path ||
                        read(change.path) != change.snapshot
                    ) renameProblem("The file changed while the diff was open: ${change.path}")
                    val document = manager.getDocument(change.file)?.takeIf(Document::isWritable)
                        ?: renameProblem("IDEA cannot write ${change.path}.")
                    val bytes = Files.readAllBytes(change.path)
                    if (decodeOpenDiffDisk(bytes)?.diskContent != change.snapshot.diskContent ||
                        document.text != normalizeOpenDiffText(change.snapshot.content)) {
                        renameProblem("The file changed while the diff was open: ${change.path}")
                    }
                    RenameBackup(change.path, change.file, document, bytes, document.text, manager.isDocumentUnsaved(document))
                }
                try {
                    saveRename(plan, backups, edited, manager, touched)
                } catch (error: Exception) {
                    restoreDocuments(touched, manager)
                    editorState?.let { state ->
                        FileEditorManager.getInstance(project).getEditors(source).filterIsInstance<TextEditor>()
                            .firstOrNull()?.editor?.let { editor -> restoreEditorPosition(editor, state) }
                    }
                    throw error
                }
                true
            }
        })
        if (!applied) return false

        var movedSourceBytes: ByteArray? = null
        var movedSourceIdentity: BasicFileAttributes? = null
        try {
            // Document saves can still be queued when the IDE write action ends.
            for ((backup, expected) in touched) {
                ManagingFS.getInstance().flushPendingUpdates(backup.file)
                val path = backup.file.toNioPath()
                if (!Files.isRegularFile(path, NOFOLLOW_LINKS) ||
                    readOpenDiffDisk(path)?.content?.let(::normalizeOpenDiffText) != expected
                ) renameProblem("IDEA did not persist the reviewed changes in $path.")
            }
            val saved = source.contentsToByteArray(false)
            if (!Files.isRegularFile(plan.source, NOFOLLOW_LINKS) ||
                !Files.readAllBytes(plan.source).contentEquals(saved) ||
                decodeOpenDiffDisk(saved)?.content?.let(::normalizeOpenDiffText) != edited.getValue(plan.source)
            ) renameProblem("The original Java file changed during Apply.")

            // A filesystem move followed by refresh keeps Git staging separate from the source approval.
            val identity = Files.readAttributes(plan.source, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            Files.move(plan.source, plan.target)
            movedSourceBytes = saved
            movedSourceIdentity = identity
            sourceDirectory.refresh(false, false)
            val renamed = LocalFileSystem.getInstance().findFileByNioFile(plan.target)
                ?: renameProblem("IDEA did not find the renamed Java file.")
            restoreEditorState(renamed, editorState)
        } catch (error: Exception) {
            val moveRollback = runCatching {
                movedSourceBytes?.let { saved ->
                    val before = checkNotNull(movedSourceIdentity)
                    val after = Files.readAttributes(plan.target, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    if (!after.isRegularFile || before.fileKey() != after.fileKey() ||
                        before.creationTime() != after.creationTime() || before.lastModifiedTime() != after.lastModifiedTime() ||
                        !Files.readAllBytes(plan.target).contentEquals(saved)
                    ) {
                        renameProblem("The renamed file changed after it was written: ${plan.target}")
                    }
                    Files.move(plan.target, plan.source)
                    sourceDirectory.refresh(false, false)
                }
            }
            val documentsToRestore = if (moveRollback.isSuccess) touched else touched.filter { it.first.path != plan.source }
            val documentRollback = runCatching {
                WriteCommandAction.runWriteCommandAction(project, commandName, null, Runnable {
                    restoreDocuments(documentsToRestore, manager)
                })
                if (moveRollback.isSuccess) {
                    LocalFileSystem.getInstance().findFileByNioFile(plan.source)?.let { restoreEditorState(it, editorState) }
                }
            }
            val moveError = moveRollback.exceptionOrNull()
            val documentError = documentRollback.exceptionOrNull()
            if (moveError != null || documentError != null) throw JavaRenameProblem(
                "IDEA could not completely restore the Java rename: ${moveError?.message ?: documentError?.message}", error,
            ).apply {
                moveError?.let(::addSuppressed)
                documentError?.let(::addSuppressed)
            }
            throw JavaRenameProblem("IDEA could not persist the reviewed Java files. The rename was rolled back.", error)
        }
        return true
    }

    private fun saveRename(
        plan: JavaRenamePlan,
        backups: List<RenameBackup>,
        edited: Map<Path, String>,
        manager: FileDocumentManager,
        touched: MutableList<Pair<RenameBackup, String>>,
    ) {
        for ((backup, change) in backups.zip(plan.files)) {
            if (!backup.matchesDisk(change.path)) renameProblem("The file changed during Apply: ${change.path}")
            val content = edited.getValue(change.path)
            if (backup.text == content && !backup.wasUnsaved) continue
            touched += backup to content
            change.snapshot.diskFormat?.let { restoreOpenDiffDiskFormat(backup.file, it) }
            backup.document.setText(content)
            manager.saveDocumentAsIs(backup.document)
            if (manager.isDocumentUnsaved(backup.document)) renameProblem("IDEA could not save ${change.path}.")
        }
        if (!Files.notExists(plan.target, NOFOLLOW_LINKS)) renameProblem("The new Java file appeared during Apply.")
    }

    private fun restoreDocuments(
        touched: List<Pair<RenameBackup, String>>,
        manager: FileDocumentManager,
    ) {
        val rollbackErrors = mutableListOf<String>()
        for ((backup, written) in touched.asReversed()) {
            runCatching {
                val path = backup.path
                val file = backup.file.takeIf { it.isValid && it.toNioPath() == path }
                    ?: LocalFileSystem.getInstance().findFileByNioFile(path)
                    ?: renameProblem("IDEA cannot find the file to restore: $path")
                val document = if (file == backup.file) backup.document else manager.getDocument(file)
                    ?: renameProblem("IDEA cannot restore the document: $path")
                val saved = file.contentsToByteArray(false)
                if (!backup.matchesDisk(path, saved)) renameProblem("The file changed after it was written: $path")
                if (!saved.contentEquals(backup.bytes)) {
                    if (decodeOpenDiffDisk(saved)?.content?.let(::normalizeOpenDiffText) != written) {
                        renameProblem("The file changed after it was written: $path")
                    }
                    // Restore through VFS even if the approved write was still queued and disk is unchanged.
                    file.setBinaryContent(backup.bytes)
                }
                manager.reloadFromDisk(document, project)
                if (backup.wasUnsaved) document.setText(backup.text)
            }.onFailure { rollbackErrors += backup.path.toString() }
        }
        if (rollbackErrors.isNotEmpty()) renameProblem("The rename failed and IDEA could not restore these files:\n${rollbackErrors.joinToString("\n")}")
    }

    private fun captureEditorState(file: VirtualFile): RenameEditorState? {
        val manager = FileEditorManager.getInstance(project)
        val editor = manager.getEditors(file).filterIsInstance<TextEditor>().firstOrNull()?.editor ?: return null
        return RenameEditorState(
            editor.caretModel.offset, editor.selectionModel.selectionStart, editor.selectionModel.selectionEnd,
            editor.scrollingModel.horizontalScrollOffset, editor.scrollingModel.verticalScrollOffset,
            file in manager.selectedFiles,
        )
    }

    private fun restoreEditorState(file: VirtualFile, state: RenameEditorState?) {
        if (state == null) return
        val editor = FileEditorManager.getInstance(project)
            .openTextEditor(OpenFileDescriptor(project, file, state.offset), state.selected)
            ?: renameProblem("IDEA could not reopen the Java editor for ${file.name}.")
        restoreEditorPosition(editor, state)
    }

    private fun restoreEditorPosition(editor: com.intellij.openapi.editor.Editor, state: RenameEditorState) {
        val length = editor.document.textLength
        editor.selectionModel.setSelection(state.selectionStart.coerceAtMost(length), state.selectionEnd.coerceAtMost(length))
        editor.caretModel.moveToOffset(state.offset.coerceAtMost(length))
        editor.scrollingModel.scrollHorizontally(state.horizontalScroll)
        editor.scrollingModel.scrollVertically(state.verticalScroll)
    }

    private fun modificationCount() = PsiModificationTracker.getInstance(project).modificationCount

    private fun showConflict(message: String, complete: (Boolean, String) -> Unit) {
        Messages.showErrorDialog(project, message, "Java Rename Conflict")
        complete(false, message)
    }

    private fun Throwable.renameMessage() = if (this is JavaRenameProblem) message.orEmpty()
    else "IDEA could not prepare or apply the Java rename."

    private data class RenameEditorState(
        val offset: Int, val selectionStart: Int, val selectionEnd: Int,
        val horizontalScroll: Int, val verticalScroll: Int, val selected: Boolean,
    )

    private data class RenameBackup(val path: Path, val file: VirtualFile, val document: Document, val bytes: ByteArray, val text: String, val wasUnsaved: Boolean) {
        fun matchesDisk(path: Path, saved: ByteArray = bytes): Boolean {
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return false
            val disk = Files.readAllBytes(path)
            return disk.contentEquals(bytes) || disk.contentEquals(saved)
        }
    }
}

private class JavaRenameDialog(
    private val project: Project,
    private val root: Path,
    private val plan: JavaRenamePlan,
    private val complete: (Map<Path, String>?) -> Unit,
) : DialogWrapper(project) {
    private val documents = linkedMapOf<Path, Document>()
    private var decided = false

    init {
        title = "Review Java Rename — ${plan.source.fileName} → ${plan.target.fileName}"
        setModal(false)
        setOKButtonText("Apply")
        setCancelButtonText("Reject")
        okAction.putValue(DEFAULT_ACTION, false)
        cancelAction.putValue(DEFAULT_ACTION, true)
        init()
    }

    override fun createCenterPanel(): JComponent {
        val diff = DiffManager.getInstance().createRequestPanel(project, disposable, null)
        val factory = DiffContentFactory.getInstance()
        val requests = plan.files.map { change ->
            val target = if (change.path == plan.source) plan.target else change.path
            val type = FileTypeManager.getInstance().getFileTypeByFileName(target.fileName.toString())
            val proposed = factory.createEditable(project, change.proposed, type)
            documents[change.path] = proposed.document
            SimpleDiffRequest(
                title, factory.create(project, change.snapshot.content, type), proposed,
                root.relativize(change.path).toString(), root.relativize(target).toString(),
            ).apply {
                putUserData(DiffUserDataKeys.FORCE_READ_ONLY_CONTENTS, booleanArrayOf(true, false))
                putUserData(DiffUserDataKeys.PREFERRED_FOCUS_SIDE, Side.RIGHT)
            }
        }
        val labels = plan.files.map {
            val path = root.relativize(it.path).toString()
            if (it.path == plan.source) "$path → ${plan.target.fileName}" else path
        }
        val list = JBList(labels).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            addListSelectionListener {
                if (!it.valueIsAdjusting && selectedIndex >= 0) diff.setRequest(requests[selectedIndex])
            }
            selectedIndex = 0
        }
        return JSplitPane(JSplitPane.HORIZONTAL_SPLIT, JBScrollPane(list), diff.component).apply {
            dividerLocation = 290
            preferredSize = Dimension(1150, 650)
        }
    }

    override fun doOKAction() {
        if (decided) return
        decided = true
        val edited = documents.mapValues { (_, document) -> document.text }
        super.doOKAction()
        complete(edited)
    }

    override fun doCancelAction() {
        if (decided) return
        decided = true
        super.doCancelAction()
        complete(null)
    }
}
