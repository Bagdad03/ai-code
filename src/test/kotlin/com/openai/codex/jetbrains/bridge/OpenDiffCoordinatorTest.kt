// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains.bridge

import com.intellij.diff.comparison.ComparisonManagerImpl
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import kotlin.io.path.createTempDirectory

class OpenDiffCoordinatorTest {
    @Test
    fun `openDiff accepts a generated Java rename without agent-supplied replacement text`() {
        val request = toolParams(operation = "renameJavaClass", content = "", path = "PaymentReportAddressOptions.java")
        val arguments = request["arguments"] as JsonObject
        val params = JsonObject(request + ("arguments" to JsonObject(
            arguments + ("newPath" to JsonPrimitive("PaymentReportAddressDTO.java")),
        )))
        assertEquals("renameJavaClass", OpenDiffToolProtocol.parse(params)?.operation?.wireName)
        assertNull(OpenDiffToolProtocol.parse(JsonObject(params + ("arguments" to JsonObject(
            (params["arguments"] as JsonObject) + ("content" to JsonPrimitive("unreviewed replacement")),
        )))))
    }

    @Test
    fun `a Java rename reports a disk failure after the IDE write`() {
        val root = createTempDirectory()
        val params = toolParams(operation = "renameJavaClass", content = "", path = "Old.java")
        val arguments = params.getValue("arguments") as JsonObject
        val coordinator = OpenDiffCoordinator(
            OpenDiffValidator(root, object : OpenDiffSnapshotStore {
                override fun read(path: Path) = Files.readString(path)
            }),
            OpenDiffPresenter { _, _ -> error("A class rename must have a multi-file review") },
            OpenDiffWriter { _, _ -> error("A class rename must have a single batch writer") },
            javaRenames = object : JavaRenameReview {
                override fun review(request: OpenDiffRequest, isActive: () -> Boolean, commit: (() -> Boolean) -> Boolean, complete: (Boolean, String) -> Unit) {
                    assertTrue(commit { true })
                    complete(false, "IDEA could not persist the reviewed Java files.")
                }

                override fun dismiss(request: OpenDiffRequest) = error("The review has already ended")
            },
        )
        val results = mutableListOf<Pair<Boolean, String>>()
        coordinator.toolRequested(JsonPrimitive("rename"), JsonObject(params + ("arguments" to JsonObject(
            arguments + ("newPath" to JsonPrimitive("New.java")),
        )))) { success, message -> results += success to message }

        assertEquals(listOf(false to "IDE_DIFF_REJECTED: IDEA could not persist the reviewed Java files."), results)
    }

    @Test
    fun `a saved single-file openDiff schema is still accepted`() {
        val schema = OpenDiffToolProtocol.toolDefinition["inputSchema"] as JsonObject
        val properties = schema["properties"] as JsonObject
        val operation = Json.parseToJsonElement("""{"type":"string","enum":["update","add"]}""")
        val legacy = JsonObject(schema + ("properties" to JsonObject(properties + ("operation" to operation))))
        assertTrue(OpenDiffToolProtocol.supportsSavedSchema(legacy))
        assertFalse(OpenDiffToolProtocol.supportsSavedSchema(JsonObject(emptyMap())))
    }

    @Test
    fun `withdrawing a Java rename dismisses the review and revokes its Apply`() {
        val root = createTempDirectory()
        val source = Files.writeString(root.resolve("PaymentReportAddressOptions.java"), "before\n")
        val target = root.resolve("PaymentReportAddressDTO.java")
        var savedApply: ((() -> Boolean) -> Boolean)? = null
        var dismissed = false
        val coordinator = OpenDiffCoordinator(
            OpenDiffValidator(root, object : OpenDiffSnapshotStore {
                override fun read(path: Path) = Files.readString(path)
            }),
            OpenDiffPresenter { _, _ -> error("A class rename must have a multi-file review") },
            OpenDiffWriter { _, _ -> error("A class rename must have a single batch writer") },
            javaRenames = object : JavaRenameReview {
                override fun review(request: OpenDiffRequest, isActive: () -> Boolean, commit: (() -> Boolean) -> Boolean, complete: (Boolean, String) -> Unit) {
                    assertTrue(isActive())
                    savedApply = commit
                }

                override fun dismiss(request: OpenDiffRequest) { dismissed = true }
            },
        )
        val params = toolParams(operation = "renameJavaClass", content = "", path = source.fileName.toString())
        val arguments = params.getValue("arguments") as JsonObject
        val id = JsonPrimitive("rename")
        coordinator.toolRequested(id, JsonObject(params + ("arguments" to JsonObject(
            arguments + ("newPath" to JsonPrimitive(target.fileName.toString())),
        )))) { _, _ -> error("A withdrawn call must not send a result") }
        coordinator.withdraw(id)
        assertTrue(dismissed)
        assertFalse(checkNotNull(savedApply).invoke { Files.move(source, target); true })
        assertEquals("before\n", Files.readString(source))
        assertFalse(Files.exists(target))
    }

    private val comparison = ComparisonManagerImpl()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun validator(root: Path, snapshots: OpenDiffSnapshotStore) =
        OpenDiffValidator(root, snapshots) { comparison }

    @Test
    fun `parses only the strict stable openDiff schema`() {
        val request = OpenDiffToolProtocol.parse(toolParams()) ?: error("openDiff request")

        assertNotNull(request)
        assertEquals(OpenDiffOperation.UPDATE, request.operation)
        assertNull(OpenDiffToolProtocol.parse(toolParams(extra = "unexpected")))
        assertNull(OpenDiffToolProtocol.parse(toolParams(operation = "unknown")))
        assertNull(OpenDiffToolProtocol.parse(toolParams(content = null)))
    }

    @Test
    fun `accepts only a single file update or creation`() {
        val root = createTempDirectory("open-diff-validator")
        val old = root.resolve("old.txt")
        Files.writeString(old, "before\n")
        val snapshots = Snapshots()
        val validator = validator(root, snapshots)

        assertEquals("before\n", validator.prepare(request(OpenDiffOperation.UPDATE, "old.txt", "old.txt", "after\n", "before\n"))?.currentContent)
        assertEquals("", validator.prepare(request(OpenDiffOperation.ADD, "new.txt", "new.txt", "created\n", ""))?.currentContent)
        assertNull(validator.prepare(request(OpenDiffOperation.DELETE, "old.txt", "old.txt", "", "before\n")))
        assertNull(validator.prepare(request(OpenDiffOperation.MOVE, "old.txt", "moved.txt", "moved\n", "before\n")))
    }

    @Test
    fun `Windows line endings do not make a matching preimage stale`() {
        val root = createTempDirectory("open-diff-crlf")
        Files.writeString(root.resolve("source.txt"), "before\r\n")
        val validator = validator(root, Snapshots())

        val proposal = validator.prepare(request(OpenDiffOperation.UPDATE, "source.txt", "source.txt", "after", "before\n"))

        assertEquals("before\n", proposal?.currentContent)
    }

    @Test
    fun `reads UTF text format from the persisted byte order mark and line separator`() {
        val file = createTempDirectory("open-diff-encoding").resolve("source.txt")
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        Files.write(file, bom + "line café\r\n".toByteArray(StandardCharsets.UTF_16LE))

        val snapshot = readOpenDiffDisk(file) ?: error("UTF-16 file expected")

        assertEquals("line café\r\n", snapshot.content)
        assertEquals(OpenDiffDiskFormat(StandardCharsets.UTF_16LE, bom.toList(), "\r\n"), snapshot.diskFormat)
    }

    @Test
    fun `a disjoint live editor edit survives application of reviewer content`() {
        val root = createTempDirectory("open-diff-live")
        val file = root.resolve("source.txt")
        Files.writeString(file, "header\nbody\nfooter\n")
        val snapshots = Snapshots()
        val presenter = DeferredPresenter()
        var written: String? = null
        val coordinator = OpenDiffCoordinator(
            validator(root, snapshots),
            presenter,
            OpenDiffWriter { _, content -> written = content; true },
        )
        val responses = mutableListOf<Boolean>()
        coordinator.toolRequested(
            JsonPrimitive(7),
            toolParams(content = "header\nproposal\nfooter\n", preimage = "header\nbody\nfooter\n"),
        ) { success, _ -> responses += success }

        snapshots.unsaved[file.toRealPath()] = "local header\nbody\nfooter\n"
        presenter.complete(OpenDiffCompletion.Apply("header\nreviewer\nfooter\n"))

        assertEquals("local header\nreviewer\nfooter\n", written)
        assertEquals(listOf(true), responses)
    }

    @Test
    fun `an editor based on older disk content cannot overwrite a preexisting external edit`() {
        val root = createTempDirectory("open-diff-older-editor")
        val file = root.resolve("source.txt")
        Files.writeString(file, "external change\n")
        val snapshots = Snapshots()
        snapshots.unsaved[file.toRealPath()] = "unsaved edit\n"
        snapshots.externallyChanged.add(file.toRealPath())
        val presenter = DeferredPresenter()
        val responses = mutableListOf<Boolean>()
        val coordinator = OpenDiffCoordinator(
            validator(root, snapshots), presenter,
            OpenDiffWriter { proposal, content -> Files.writeString(proposal.target, content); true },
        )

        coordinator.toolRequested(JsonPrimitive(15), toolParams(preimage = "external change\n")) { success, _ -> responses += success }
        presenter.complete(OpenDiffCompletion.Apply("reviewed\n"))

        assertNull(presenter.proposal)
        assertEquals("external change\n", Files.readString(file))
        assertEquals(listOf(false), responses)
    }

    @Test
    fun `fails closed for traversal and symlink escape`() {
        val root = createTempDirectory("open-diff-paths")
        val outside = createTempDirectory("open-diff-outside")
        val linked = root.resolve("linked")
        val validator = validator(root, Snapshots())

        assertNull(validator.prepare(request(OpenDiffOperation.ADD, "../outside.txt", "../outside.txt", "x", "")))
        org.junit.Assume.assumeTrue(runCatching { Files.createSymbolicLink(linked, outside) }.isSuccess)
        assertNull(validator.prepare(request(OpenDiffOperation.ADD, "linked/escape.txt", "linked/escape.txt", "x", "")))
        assertNull(validator.prepare(request(OpenDiffOperation.ADD, "linked/missing/escape.txt", "linked/missing/escape.txt", "x", "")))
    }

    @Test
    fun `an explicit native absolute path resolves outside the project`() {
        val root = createTempDirectory("open-diff-root")
        val outside = createTempDirectory("open-diff-absolute").resolve("outside.txt")
        Files.writeString(outside, "before")
        val validator = validator(root, Snapshots())

        assertEquals(outside.toRealPath(), validator.prepare(request(
            OpenDiffOperation.UPDATE, outside.toString(), outside.toString(), "after", "before",
        ))?.target)
    }

    @Test
    fun `a clean rebase of a stale initial preimage is shown against live content`() {
        val root = createTempDirectory("open-diff-initial")
        Files.writeString(root.resolve("source.txt"), "local header\nbody\nfooter\n")
        val validator = validator(root, Snapshots())

        val proposal = validator.prepare(request(
            OpenDiffOperation.UPDATE, "source.txt", "source.txt",
            "header\nreviewed body\nfooter\n", "header\nbody\nfooter\n",
        )) ?: error("Rebased proposal expected")

        assertEquals("local header\nbody\nfooter\n", proposal.reviewBase)
        assertEquals("local header\nreviewed body\nfooter\n", proposal.proposedContent)
    }

    @Test
    fun `resolving an overlapping change only prepares a second review`() {
        val root = createTempDirectory("open-diff-conflict")
        val file = root.resolve("source.txt")
        Files.writeString(file, "before\n")
        val presenter = DeferredPresenter()
        val responses = mutableListOf<Boolean>()
        val coordinator = OpenDiffCoordinator(
            validator(root, Snapshots()),
            presenter,
            OpenDiffWriter { proposal, content -> Files.writeString(proposal.target, content); true },
        )
        coordinator.toolRequested(JsonPrimitive(11), toolParams()) { success, _ -> responses += success }
        Files.writeString(file, "local\n")

        presenter.complete(OpenDiffCompletion.Apply("reviewed\n"))
        assertEquals("local\n", Files.readString(file))
        assertEquals("before\n", presenter.conflict?.proposal?.reviewBase)
        assertEquals("local\n", presenter.conflict?.live?.content)
        assertEquals("reviewed\n", presenter.conflict?.reviewerContent)

        presenter.resolve("merged\n")
        assertEquals("local\n", Files.readString(file))
        assertEquals(emptyList<Boolean>(), responses)
        assertEquals("local\n", presenter.proposal?.reviewBase)
        assertEquals("merged\n", presenter.proposal?.proposedContent)

        presenter.complete(OpenDiffCompletion.Apply("modified during second review\n"))
        assertEquals("modified during second review\n", Files.readString(file))
        assertEquals(listOf(true), responses)
    }

    @Test
    fun `applying a new file with missing parents writes the reviewed content`() {
        val root = temporaryFolder.newFolder().toPath().toRealPath()
        val path = "plugins/lk-fl-codex/plugin.json"
        val file = root.resolve(path)
        val presenter = DeferredPresenter()
        val responses = mutableListOf<Boolean>()
        val coordinator = OpenDiffCoordinator(validator(root, Snapshots()), presenter, newFileWriter())

        coordinator.toolRequested(JsonPrimitive(21), toolParams(operation = "add", preimage = "", path = path)) { success, _ ->
            responses += success
        }

        assertEquals(file, presenter.proposal?.target)
        assertFalse(Files.exists(root.resolve("plugins")))
        presenter.complete(OpenDiffCompletion.Apply("{\"reviewed\": true}\n"))

        assertEquals(listOf(true), responses)
        assertEquals("{\"reviewed\": true}\n", Files.readString(file))
    }

    @Test
    fun `rejecting a new file with missing parents leaves the directory tree untouched`() {
        val root = temporaryFolder.newFolder().toPath().toRealPath()
        val path = "plugins/lk-fl-codex/plugin.json"
        val presenter = DeferredPresenter()
        val responses = mutableListOf<Boolean>()
        val coordinator = OpenDiffCoordinator(validator(root, Snapshots()), presenter, newFileWriter())

        coordinator.toolRequested(JsonPrimitive(22), toolParams(operation = "add", preimage = "", path = path)) { success, _ ->
            responses += success
        }

        assertEquals(root.resolve(path), presenter.proposal?.target)
        assertFalse(Files.exists(root.resolve("plugins")))
        presenter.complete(OpenDiffCompletion.Reject)

        assertEquals(listOf(false), responses)
        assertFalse(Files.exists(root.resolve("plugins")))
    }

    @Test
    fun `rejecting a Manual proposal reports the comment on the pending request without writing`() {
        val root = temporaryFolder.newFolder().toPath().toRealPath()
        val path = "new.txt"
        val presenter = DeferredPresenter()
        val responses = mutableListOf<Pair<Boolean, String>>()
        val coordinator = OpenDiffCoordinator(validator(root, Snapshots()), presenter, newFileWriter())

        coordinator.toolRequested(JsonPrimitive(23), toolParams(operation = "add", preimage = "", path = path)) { success, detail ->
            responses += success to detail
        }
        presenter.complete(OpenDiffCompletion.RejectWithFeedback("Keep the API stable.\nUse the existing name."))

        assertEquals(
            listOf(false to "IDE_DIFF_REJECTED: Reviewer rejected the source edit with feedback:\nKeep the API stable.\nUse the existing name."),
            responses,
        )
        assertFalse(Files.exists(root.resolve(path)))
    }

    @Test
    fun `applying a nested add rejects a parent that became a regular file`() {
        val root = temporaryFolder.newFolder().toPath().toRealPath()
        val path = "plugins/lk-fl-codex/plugin.json"
        val presenter = DeferredPresenter()
        val responses = mutableListOf<Boolean>()
        val coordinator = OpenDiffCoordinator(validator(root, Snapshots()), presenter, newFileWriter())

        coordinator.toolRequested(JsonPrimitive(23), toolParams(operation = "add", preimage = "", path = path)) { success, _ ->
            responses += success
        }

        assertEquals(root.resolve(path), presenter.proposal?.target)
        val parent = Files.writeString(root.resolve("plugins"), "created elsewhere")
        presenter.complete(OpenDiffCompletion.Apply("reviewed"))

        assertEquals(listOf(false), responses)
        assertEquals("created elsewhere", Files.readString(parent))
    }

    @Test
    fun `a target created while add is in review is preserved`() {
        val root = createTempDirectory("open-diff-created")
        val file = root.resolve("source.txt")
        val presenter = DeferredPresenter()
        val responses = mutableListOf<Boolean>()
        val coordinator = OpenDiffCoordinator(
            validator(root, Snapshots()), presenter,
            OpenDiffWriter { proposal, content -> Files.writeString(proposal.target, content); true },
        )
        coordinator.toolRequested(JsonPrimitive(12), toolParams(operation = "add", preimage = "")) { success, _ -> responses += success }

        Files.writeString(file, "created elsewhere\n")
        presenter.complete(OpenDiffCompletion.Apply("reviewed\n"))

        assertEquals("created elsewhere\n", Files.readString(file))
        assertEquals(listOf(false), responses)
    }

    @Test
    fun `withdrawal during writer preparation prevents a commit and reply`() {
        val root = createTempDirectory("open-diff-withdraw")
        val file = root.resolve("source.txt")
        Files.writeString(file, "before\n")
        val presenter = DeferredPresenter()
        val id = JsonPrimitive(13)
        val responses = mutableListOf<Boolean>()
        lateinit var coordinator: OpenDiffCoordinator
        val writer = object : OpenDiffWriter {
            override fun apply(proposal: PreparedOpenDiff, reviewerContent: String): Boolean {
                Files.writeString(proposal.target, reviewerContent)
                return true
            }

            override fun applyChecked(proposal: PreparedOpenDiff, reviewerContent: String, commit: (() -> Boolean) -> Boolean): Boolean {
                coordinator.withdraw(id)
                return commit { apply(proposal, reviewerContent) }
            }
        }
        coordinator = OpenDiffCoordinator(validator(root, Snapshots()), presenter, writer)
        coordinator.toolRequested(id, toolParams()) { success, _ -> responses += success }

        presenter.complete(OpenDiffCompletion.Apply("reviewed\n"))

        assertEquals("before\n", Files.readString(file))
        assertEquals(emptyList<Boolean>(), responses)
    }

    @Test
    fun `an invalidated relay lease at the commit gate prevents writing and replying`() {
        val root = createTempDirectory("open-diff-lease")
        val file = root.resolve("source.txt")
        Files.writeString(file, "before\n")
        val presenter = DeferredPresenter()
        val responses = mutableListOf<Boolean>()
        var active = true
        val coordinator = OpenDiffCoordinator(
            validator(root, Snapshots()), presenter,
            OpenDiffWriter { proposal, content -> Files.writeString(proposal.target, content); true },
        )
        coordinator.toolRequested(JsonPrimitive(16), toolParams(), { active }, {
            active = false
            false
        }) { success, _ -> responses += success }

        presenter.complete(OpenDiffCompletion.Apply("reviewed\n"))

        assertEquals("before\n", Files.readString(file))
        assertEquals(emptyList<Boolean>(), responses)
    }

    @Test
    fun `a source change before acquiring the write gate is merged before committing`() {
        val root = createTempDirectory("open-diff-write-race")
        val file = root.resolve("source.txt")
        Files.writeString(file, "header\nbody\n")
        val presenter = DeferredPresenter()
        val responses = mutableListOf<Boolean>()
        val writer = object : OpenDiffWriter {
            override fun apply(proposal: PreparedOpenDiff, reviewerContent: String): Boolean {
                Files.writeString(proposal.target, reviewerContent)
                return true
            }

            override fun applyChecked(proposal: PreparedOpenDiff, reviewerContent: String, commit: (() -> Boolean) -> Boolean): Boolean {
                Files.writeString(file, "changed header\nbody\n")
                return commit { apply(proposal, reviewerContent) }
            }
        }
        val coordinator = OpenDiffCoordinator(validator(root, Snapshots()), presenter, writer)
        coordinator.toolRequested(JsonPrimitive(14), toolParams(preimage = "header\nbody\n")) { success, _ -> responses += success }

        presenter.complete(OpenDiffCompletion.Apply("header\nreviewed\n"))

        assertEquals("changed header\nreviewed\n", Files.readString(file))
        assertEquals(listOf(true), responses)
    }

    @Test
    fun `applies exactly reviewer edited content once after the IDE callback`() {
        val root = createTempDirectory("open-diff-apply")
        val file = root.resolve("source.txt")
        Files.writeString(file, "before\n")
        val snapshots = Snapshots()
        val presenter = DeferredPresenter()
        var writeCount = 0
        var written: String? = null
        val coordinator = OpenDiffCoordinator(
            validator(root, snapshots),
            presenter,
            OpenDiffWriter { _, content -> writeCount += 1; written = content; true },
        )
        val responses = mutableListOf<Pair<Boolean, String>>()

        coordinator.toolRequested(JsonPrimitive(7), toolParams(), { success, detail -> responses += success to detail })
        assertEquals(0, writeCount)
        presenter.complete(OpenDiffCompletion.Apply("reviewer-edited\n"))
        presenter.complete(OpenDiffCompletion.Reject)

        assertEquals(1, writeCount)
        assertEquals("reviewer-edited\n", written)
        assertEquals(1, responses.size)
        assertTrue(responses.single().first)
    }

    @Test
    fun `reject close stale disposal and duplicate ids never write or reply twice`() {
        val root = createTempDirectory("open-diff-reject")
        val file = root.resolve("source.txt")
        Files.writeString(file, "before\n")
        val snapshots = Snapshots()
        val presenter = DeferredPresenter()
        var writes = 0
        val coordinator = OpenDiffCoordinator(
            validator(root, snapshots),
            presenter,
            OpenDiffWriter { _, _ -> writes += 1; true },
        )
        val responses = mutableListOf<Boolean>()

        coordinator.toolRequested(JsonPrimitive("same"), toolParams(), { success, _ -> responses += success })
        coordinator.toolRequested(JsonPrimitive("same"), toolParams(), { success, _ -> responses += success })
        coordinator.toolRequested(JsonPrimitive("same-call-new-request"), toolParams(), { success, _ -> responses += success })
        presenter.complete(OpenDiffCompletion.Reject)
        presenter.complete(OpenDiffCompletion.Apply("ignored"))
        assertEquals(listOf(false, false), responses)
        assertEquals(0, writes)

        val stalePresenter = DeferredPresenter()
        val stale = OpenDiffCoordinator(validator(root, snapshots), stalePresenter, OpenDiffWriter { _, _ -> writes += 1; true })
        stale.toolRequested(JsonPrimitive("stale"), toolParams(), { success, _ -> responses += success })
        Files.writeString(file, "changed\n")
        stalePresenter.complete(OpenDiffCompletion.Apply("reviewer"))
        stalePresenter.resolve(null)
        assertEquals(listOf(false, false, false), responses)
        assertEquals(0, writes)

        val closingPresenter = DeferredPresenter()
        val closing = OpenDiffCoordinator(validator(root, snapshots), closingPresenter, OpenDiffWriter { _, _ -> writes += 1; true })
        Files.writeString(file, "before\n")
        closing.toolRequested(JsonPrimitive("close"), toolParams(), { success, _ -> responses += success })
        closing.close()
        closingPresenter.complete(OpenDiffCompletion.Apply("ignored"))
        assertFalse(responses.last())
        assertEquals(0, writes)
    }

    private fun request(
        operation: OpenDiffOperation,
        oldPath: String,
        newPath: String,
        content: String,
        preimage: String,
    ) = OpenDiffRequest("call", "thread", "turn", operation, oldPath, newPath, content, preimage)

    private fun toolParams(
        operation: String = "update",
        content: String? = "after\n",
        extra: String? = null,
        preimage: String = "before\n",
        path: String = "source.txt",
    ): JsonObject {
        val arguments = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
            "operation" to JsonPrimitive(operation),
            "oldPath" to JsonPrimitive(path),
            "newPath" to JsonPrimitive(path),
            "preimage" to JsonPrimitive(preimage),
        )
        content?.let { arguments["content"] = JsonPrimitive(it) }
        extra?.let { arguments[it] = JsonPrimitive(true) }
        return JsonObject(
            mapOf(
                "tool" to JsonPrimitive("openDiff"),
                "callId" to JsonPrimitive("call"),
                "threadId" to JsonPrimitive("thread"),
                "turnId" to JsonPrimitive("turn"),
                "arguments" to JsonObject(arguments),
            ),
        )
    }

    private fun newFileWriter() = OpenDiffWriter { proposal, content ->
        Files.createDirectories(proposal.target.parent)
        Files.writeString(proposal.target, content, CREATE_NEW)
        true
    }

    private class Snapshots : OpenDiffSnapshotStore {
        val unsaved = mutableMapOf<Path, String>()
        val externallyChanged = mutableSetOf<Path>()

        override fun read(path: Path): String? = path.takeIf(Files::isRegularFile)?.let(Files::readString)

        override fun readSnapshot(path: Path): OpenDiffSourceSnapshot? {
            val disk = read(path) ?: return null
            val edited = unsaved[path] ?: return OpenDiffSourceSnapshot(disk)
            return OpenDiffSourceSnapshot(edited, disk, unsaved = true, backingFileChanged = path in externallyChanged)
        }

        override fun hasUnsavedDocument(path: Path): Boolean = path in unsaved
    }

    private class DeferredPresenter : OpenDiffPresenter {
        private var callback: ((OpenDiffCompletion) -> Unit)? = null
        private var mergeCallback: ((String?) -> Unit)? = null
        var proposal: PreparedOpenDiff? = null
            private set
        var conflict: OpenDiffConflict? = null
            private set

        override fun present(proposal: PreparedOpenDiff, complete: (OpenDiffCompletion) -> Unit) {
            this.proposal = proposal
            callback = complete
        }

        override fun merge(conflict: OpenDiffConflict, isActive: () -> Boolean, complete: (String?) -> Unit) {
            this.conflict = conflict
            mergeCallback = complete
        }

        fun complete(completion: OpenDiffCompletion) = callback?.invoke(completion)

        fun resolve(content: String?) = mergeCallback?.invoke(content)
    }
}
