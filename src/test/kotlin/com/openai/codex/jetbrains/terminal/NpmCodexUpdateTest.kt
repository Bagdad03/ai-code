package com.openai.codex.jetbrains.terminal

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NpmCodexUpdateTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val temp: Path get() = folder.root.toPath()

    private fun createNpm(directory: Path): Path {
        val command = Files.createFile(directory.resolve("npm.cmd"))
        assertTrue(command.toFile().setExecutable(true))
        return command
    }

    @Test
    fun `npm lookup respects PATH order including quoted directories with spaces`() {
        val first = Files.createDirectory(temp.resolve("first node"))
        val second = Files.createDirectory(temp.resolve("second node"))
        val firstNpm = createNpm(first)
        val secondNpm = createNpm(second)

        assertEquals(firstNpm, findNpmCommand(mapOf("Path" to "\"$first\";$second")))
        assertEquals(secondNpm, findNpmCommand(mapOf("PATH" to "$second;$first")))
    }

    @Test
    fun `npm lookup never searches a prefix of a quoted PATH entry containing a semicolon`() {
        val prefix = Files.createDirectory(temp.resolve("node js"))
        createNpm(prefix)
        val quoted = Files.createDirectory(temp.resolve("node js;other"))
        val fallback = Files.createDirectory(temp.resolve("fallback"))
        val environment = mapOf("Path" to "\"$quoted\";$fallback")

        assertNull(findNpmCommand(environment))
        assertEquals(createNpm(fallback), findNpmCommand(environment))
        assertEquals(createNpm(quoted), findNpmCommand(environment))
    }

    @Test
    fun `npm lookup ignores an unterminated quoted PATH entry`() {
        val bin = Files.createDirectory(temp.resolve("bin"))
        createNpm(bin)
        assertNull(findNpmCommand(mapOf("Path" to "\"$bin;$bin")))
    }

    @Test
    fun `npm lookup skips invalid entries and requires a regular file`() {
        Files.createDirectory(temp.resolve("npm.cmd"))
        assertNull(findNpmCommand(emptyMap()))
        val invalid = ";relative;\u0000;$temp"
        assertNull(findNpmCommand(mapOf("Path" to invalid)))
        val bin = Files.createDirectory(temp.resolve("bin"))
        val npm = createNpm(bin)
        assertEquals(npm, findNpmCommand(mapOf("Path" to "$invalid;$bin")))
    }

    @Test
    fun `offers a newer stable release for the selected npm shim and native executable`() {
        val fixture = Fixture()
        for (executable in listOf(fixture.shim, fixture.native)) {
            val offer = checkNotNull(fixture.updater.findOffer(executable))
            assertEquals(executable, offer.executable)
            assertEquals("0.172.0", offer.installed)
            assertEquals("0.177.4", offer.version)
        }
    }

    @Test
    fun `skips external executables and a shim that does not launch the npm package`() {
        val fixture = Fixture()
        val external = Files.createFile(temp.resolve("codex.exe"))
        assertNull(fixture.updater.findOffer(external))
        Files.writeString(fixture.shim, "@echo Custom Codex")
        assertNull(fixture.updater.findOffer(fixture.shim))
        assertEquals(0, fixture.metadataRequests)
    }

    @Test
    fun `compares numeric versions and ignores prerelease or invalid metadata`() {
        val fixture = Fixture()
        for (release in listOf("0.172.0", "0.171.99", "0.9.9", "0.177.4-alpha.1", "0.177.4& whoami")) {
            fixture.latest = release
            assertNull(fixture.updater.findOffer(fixture.shim))
        }
    }

    @Test
    fun `installs the confirmed release into the matched prefix and verifies the same executable`() {
        val fixture = Fixture()
        val offer = checkNotNull(fixture.updater.findOffer(fixture.native))
        fixture.latest = "0.178.0"
        fixture.updater.install(offer)
        assertEquals(listOf("0.177.4"), fixture.installs)
        assertEquals("0.177.4", fixture.installed)
        assertEquals(fixture.native, fixture.lastVersionProbe)
    }

    @Test
    fun `rejects a changed installation before writing and does not downgrade`() {
        val fixture = Fixture()
        val offer = checkNotNull(fixture.updater.findOffer(fixture.shim))
        fixture.setInstalled("0.178.0")
        assertThrows(IOException::class.java) { fixture.updater.install(offer) }
        fixture.setInstalled("0.172.0")
        fixture.currentPrefix = temp.resolve("other npm")
        assertThrows(IOException::class.java) { fixture.updater.install(offer) }
        assertTrue(fixture.installs.isEmpty())
    }

    @Test
    fun `npm success alone does not count as a successful update`() {
        val fixture = Fixture()
        val offer = checkNotNull(fixture.updater.findOffer(fixture.shim))
        fixture.changeVersionOnInstall = false
        assertThrows(IOException::class.java) { fixture.updater.install(offer) }
        assertEquals(listOf("0.177.4"), fixture.installs)
    }

    @Test
    fun `a second updater does not start npm while the prefix is locked`() {
        val fixture = Fixture()
        val offer = checkNotNull(fixture.updater.findOffer(fixture.shim))
        val lock = offer.prefix.resolve(".ai-code-npm-update.lock")
        FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                assertThrows(IOException::class.java) { fixture.updater.install(offer) }
                assertTrue(fixture.installs.isEmpty())
            }
        }
        fixture.updater.install(offer)
        assertEquals("0.177.4", fixture.installed)
    }

    @Test
    fun `rechecks active Codex processes before invoking npm`() {
        val fixture = Fixture()
        val offer = checkNotNull(fixture.updater.findOffer(fixture.shim))
        assertThrows(NpmCodexUpdate.InstallationInUse::class.java) {
            fixture.updater.install(offer) { true }
        }
        assertTrue(fixture.installs.isEmpty())
        assertEquals(offer.installed, fixture.installed)

        var holderChecks = 0
        assertThrows(NpmCodexUpdate.InstallationInUse::class.java) {
            fixture.updater.install(offer) { ++holderChecks == 2 }
        }
        assertTrue(fixture.installs.isEmpty())

        fixture.updater.install(offer) { false }
        assertEquals(listOf(offer.version), fixture.installs)
    }

    @Test
    fun `retries an npm update that advanced the manifest but omitted the native CLI`() {
        val fixture = Fixture()
        val offer = checkNotNull(fixture.updater.findOffer(fixture.native))
        fixture.removeNativeOnInstall = true
        val failure = assertThrows(NpmCodexUpdate.IncompleteInstall::class.java) {
            fixture.updater.install(offer)
        }
        assertNull(fixture.updater.findOffer(fixture.native))
        assertEquals(failure.retry, fixture.updater.findOffer(fixture.native, failure.retry))
        fixture.removeNativeOnInstall = false
        fixture.updater.install(failure.retry)
        assertEquals(listOf("0.177.4", "0.177.4"), fixture.installs)
        assertNull(fixture.updater.findOffer(fixture.native, failure.retry))
    }

    private inner class Fixture {
        private val prefix = Files.createDirectories(temp.resolve("npm prefix"))
        private val npm = temp.resolve("npm.cmd")
        private val pkg = Files.createDirectories(prefix.resolve("node_modules/@openai/codex"))
        val shim = Files.writeString(prefix.resolve("codex.cmd"), """@"%dp0%\node_modules\@openai\codex\bin\codex.js" %*""")
        val native = pkg.resolve("node_modules/@openai/codex-win32-x64/vendor/x86_64-pc-windows-msvc/bin/codex.exe")
        var currentPrefix = prefix
        var latest = "0.177.4"
        var installed = "0.172.0"
            private set
        var metadataRequests = 0
        var lastVersionProbe: Path? = null
        val installs = mutableListOf<String>()
        var changeVersionOnInstall = true
        var removeNativeOnInstall = false

        init {
            Files.createDirectories(native.parent)
            Files.createFile(native)
            Files.createDirectories(pkg.resolve("bin"))
            Files.createFile(pkg.resolve("bin/codex.js"))
            setInstalled(installed)
        }

        val updater = NpmCodexUpdate(npm) { executable, args, globalPrefix ->
            when {
                executable != npm -> {
                    assertEquals(listOf("--version"), args)
                    lastVersionProbe = executable
                    "codex-cli $installed"
                }
                args.first() == "prefix" -> currentPrefix.toString()
                args.first() == "view" -> {
                    assertEquals(prefix, globalPrefix)
                    assertTrue("@openai/codex@latest" in args)
                    metadataRequests++
                    "\"$latest\""
                }
                args.first() == "install" -> {
                    assertEquals(prefix, globalPrefix)
                    assertTrue("--global" in args)
                    val version = args.single { it.startsWith("@openai/codex@") }.substringAfterLast('@')
                    installs += version
                    if (changeVersionOnInstall) setInstalled(version)
                    if (removeNativeOnInstall) {
                        Files.deleteIfExists(native)
                    } else if (Files.notExists(native)) {
                        Files.createFile(native)
                    }
                    ""
                }
                else -> error("Unexpected npm command: $args")
            }
        }

        fun setInstalled(version: String) {
            installed = version
            Files.writeString(pkg.resolve("package.json"), """{"name":"@openai/codex","version":"$version","bin":{"codex":"bin/codex.js"}}""")
        }
    }
}
