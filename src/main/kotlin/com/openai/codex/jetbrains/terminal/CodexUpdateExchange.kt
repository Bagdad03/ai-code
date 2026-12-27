package com.openai.codex.jetbrains.terminal

import com.openai.codex.jetbrains.bridge.TurnKey
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.util.UUID

internal data class CodexUpdateTab(val id: UUID, val name: String, val executable: Path, val state: CodexUpdateExitState?)

internal data class CodexUpdateConsent(
    val id: UUID,
    val prefix: Path,
    val approved: Map<UUID, CodexUpdateExitState>,
    val interrupt: Boolean,
    val installing: Boolean,
)

internal data class CodexUpdatePeer(val tabs: List<CodexUpdateTab>, val consent: CodexUpdateConsent?)

/** A user-local mailbox. Its lock serializes publication, cancellation and dispatch by the owner of a tab. */
internal class CodexUpdateExchange(private val directory: Path) {
    private val process = ProcessHandle.current()
    private val started = process.info().startInstant().orElseThrow().toEpochMilli()
    private val file = directory.resolve("peer-${UUID.randomUUID()}.bin")

    fun <T : Any> transact(action: Transaction.() -> T): T? {
        FileChannel.open(directory.resolve("exchange.lock"), CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
            val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null } ?: return null
            lock.use { return Transaction().action() }
        }
    }

    fun registerLaunch(executable: Path, local: () -> CodexUpdatePeer): Boolean? {
        // A poll or update reservation in another IDEA can hold the lock briefly.
        repeat(5) { attempt ->
            if (attempt > 0) Thread.sleep(20)
            val registered = transact {
                val current = local()
                val consents = peers().mapNotNull { it.consent } + listOfNotNull(current.consent)
                if (consents.any { it.installing && executable.uses(it.prefix) }) return@transact false
                publish(current)
                true
            }
            if (registered != null) return registered
        }
        return null
    }

    inner class Transaction {
        fun peers(): List<CodexUpdatePeer> = Files.newDirectoryStream(directory, "peer-*.bin").use { entries ->
            entries.filter { it != file }.mapNotNull { path ->
                if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) > MAX_PEER_BYTES) return@mapNotNull null
                try {
                    DataInputStream(Files.newInputStream(path, NOFOLLOW_LINKS)).use inputUse@{ input ->
                        val pid = input.readLong()
                        val start = input.readLong()
                        val live = ProcessHandle.of(pid).orElse(null)
                        if (live == null || !live.isAlive || live.info().startInstant().orElse(null)?.toEpochMilli() != start) {
                            return@inputUse null
                        }
                        val peer = input.peer()
                        if (peer.consent?.installing != true &&
                            System.currentTimeMillis() - Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toMillis() > STALE_MS
                        ) {
                            return@inputUse null
                        }
                        peer
                    }.also { if (it == null) Files.deleteIfExists(path) }
                } catch (_: IllegalArgumentException) {
                    null
                } catch (_: IOException) {
                    null
                }
            }
        }

        fun publish(peer: CodexUpdatePeer) {
            if (peer.tabs.isEmpty() && peer.consent == null) {
                Files.deleteIfExists(file)
                return
            }
            val temp = Files.createTempFile(directory, "write-", ".tmp")
            try {
                DataOutputStream(Files.newOutputStream(temp)).use { output ->
                    output.writeLong(process.pid())
                    output.writeLong(started)
                    output.writeInt(peer.tabs.size)
                    peer.tabs.forEach { tab ->
                        output.writeUTF(tab.id.toString())
                        output.writeUTF(tab.name.take(512))
                        output.writeUTF(tab.executable.toString())
                        output.state(tab.state)
                    }
                    val consent = peer.consent
                    output.writeBoolean(consent != null)
                    if (consent != null) {
                        output.writeUTF(consent.id.toString())
                        output.writeUTF(consent.prefix.toString())
                        output.writeBoolean(consent.interrupt)
                        output.writeBoolean(consent.installing)
                        output.writeInt(consent.approved.size)
                        consent.approved.forEach { (id, state) ->
                            output.writeUTF(id.toString())
                            output.state(state)
                        }
                    }
                }
                if (Files.size(temp) > MAX_PEER_BYTES) throw IOException("The Codex update session list is too large.")
                Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temp)
            }
        }
    }

    companion object {
        private const val MAX_PEER_BYTES = 2L * 1024 * 1024
        private const val STALE_MS = 15_000

        fun forCurrentUser(
            localAppData: Path = Path.of(System.getenv("LOCALAPPDATA") ?: throw IOException("Local AppData is unavailable.")),
        ): CodexUpdateExchange {
            val appData = localAppData.toRealPath()
            val owner = Files.getOwner(appData)
            val directory = appData.resolve("AI-Code-System-Codex-Update-v1")
            Files.createDirectories(directory)
            if (directory.toRealPath() != directory || Files.getOwner(directory, NOFOLLOW_LINKS) != owner) {
                throw IOException("The Codex update directory is not owned by this user.")
            }
            val view = Files.getFileAttributeView(directory, AclFileAttributeView::class.java, NOFOLLOW_LINKS)
                ?: throw IOException("The Codex update directory has no Windows access controls.")
            val privateAcl = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(AclEntryPermission.entries.toSet())
                .setFlags(java.nio.file.attribute.AclEntryFlag.FILE_INHERIT, java.nio.file.attribute.AclEntryFlag.DIRECTORY_INHERIT)
                .build()
            if (view.acl != listOf(privateAcl)) view.acl = listOf(privateAcl)
            return CodexUpdateExchange(directory)
        }
    }
}

private fun DataInputStream.peer(): CodexUpdatePeer {
    val tabs = List(count()) { CodexUpdateTab(uuid(), readUTF(), Path.of(readUTF()), state()) }
    if (!readBoolean()) return CodexUpdatePeer(tabs, null)
    val id = uuid()
    val prefix = Path.of(readUTF())
    val interrupt = readBoolean()
    val installing = readBoolean()
    val size = count()
    val approvals = buildMap(size) {
        repeat(size) { put(uuid(), state() ?: throw IOException("Missing consent state.")) }
    }
    return CodexUpdatePeer(tabs, CodexUpdateConsent(id, prefix, approvals, interrupt, installing))
}

private fun DataInputStream.count(): Int = readInt().also { if (it !in 0..4096) throw IOException("Invalid session count.") }
private fun DataInputStream.uuid(): UUID = UUID.fromString(readUTF())

private fun DataInputStream.state(): CodexUpdateExitState? {
    if (!readBoolean()) return null
    val thread = readUTF()
    val prompt = readLong()
    val input = readLong()
    val turnRevision = readLong()
    val idle = readBoolean()
    val turn = if (readBoolean()) TurnKey(readUTF(), readUTF()) else null
    return CodexUpdateExitState(thread, prompt, input, turnRevision, idle, turn)
}

private fun DataOutputStream.state(state: CodexUpdateExitState?) {
    writeBoolean(state != null)
    if (state == null) return
    writeUTF(state.thread)
    writeLong(state.promptRevision)
    writeLong(state.inputRevision)
    writeLong(state.turnRevision)
    writeBoolean(state.idle)
    writeBoolean(state.turn != null)
    state.turn?.let { writeUTF(it.threadId); writeUTF(it.turnId) }
}
