package com.openai.codex.jetbrains.settings

import com.intellij.util.xmlb.XmlSerializer
import com.openai.codex.jetbrains.terminal.CodexAccountProfile.PRIMARY
import com.openai.codex.jetbrains.terminal.CodexAccountProfile.SECONDARY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppServerSelectionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `ordinary accounts use the system CLI`() {
        val settings = AiCodeSettings()
        for (profile in listOf(PRIMARY, SECONDARY)) {
            assertEquals(
                AppServerSelection(AppServerSource.SYSTEM, requiresBundled = false),
                settings.appServerSelection(profile, hostRequiresBundled = false, cachedCloudPolicy = { false }),
            )
        }
    }

    @Test
    fun `account requirements survive a settings reload`() {
        val settings = AiCodeSettings().apply { primaryManagedReads = true }
        val restored = AiCodeSettings()
        restored.loadState(XmlSerializer.deserialize(XmlSerializer.serialize(settings.state), AiCodeSettings.Settings::class.java))
        assertTrue(restored.primaryManagedReads)
        assertEquals(
            AppServerSelection(AppServerSource.BUNDLED, requiresBundled = true),
            restored.appServerSelection(PRIMARY, hostRequiresBundled = false, cachedCloudPolicy = { false }),
        )
        assertEquals(
            AppServerSelection(AppServerSource.SYSTEM, requiresBundled = false),
            restored.appServerSelection(SECONDARY, hostRequiresBundled = false, cachedCloudPolicy = { false }),
        )
    }

    @Test
    fun `managed host policy selects Bundled for both accounts`() {
        val settings = AiCodeSettings()
        for (profile in listOf(PRIMARY, SECONDARY)) {
            assertEquals(
                AppServerSelection(AppServerSource.BUNDLED, requiresBundled = true),
                settings.appServerSelection(profile, hostRequiresBundled = true, cachedCloudPolicy = { false }),
            )
        }
    }

    @Test
    fun `host recognizes an organization GitLab proxy regardless of variable case`() {
        assertTrue(hostRequiresBundledAppServer(mapOf("ai_code_gitlab_proxy_url" to "http://proxy.example:3128")))
        assertTrue(hostRequiresBundledAppServer(mapOf("AI_CODE_GITLAB_PROXY_HOST" to "git.example")))
    }

    @Test
    fun `Windows host recognizes a managed requirements file`() {
        val policy = temporary.newFolder("OpenAI", "Codex").resolve("requirements.toml")
        policy.writeText("[application.network]\n")
        assertTrue(hostRequiresBundledAppServer(emptyMap(), windows = true, windowsRequirementsFile = { policy.toPath() }))
        assertTrue(hostRequiresBundledAppServer(emptyMap(), windows = true, windowsRequirementsFile = {
            throw java.nio.file.AccessDeniedException("host requirements")
        }))
    }

    @Test
    fun `cached enterprise policy selects Bundled for the owning profile`() {
        val home = temporary.root.toPath()
        val cache = home.resolve("cloud-config-bundle-cache.json")
        assertFalse(hasCachedManagedCloudPolicy(home))
        java.nio.file.Files.writeString(cache, cacheDocument("[]"))
        assertFalse(hasCachedManagedCloudPolicy(home))
        java.nio.file.Files.writeString(cache, cacheDocument("""[{"id":"enterprise-network"}]"""))
        assertTrue(hasCachedManagedCloudPolicy(home))

        val settings = AiCodeSettings()
        assertEquals(
            AppServerSelection(AppServerSource.BUNDLED, requiresBundled = true),
            settings.appServerSelection(SECONDARY, hostRequiresBundled = false) {
                hasCachedManagedCloudPolicy(home)
            },
        )
        java.nio.file.Files.writeString(cache, "{")
        assertTrue(hasCachedManagedCloudPolicy(home))
    }

    private fun cacheDocument(requirements: String) = """
        {"signed_payload":{"bundle":{
          "requirements_toml":{"enterprise_managed":$requirements},
          "config_toml":{"enterprise_managed":[]}
        }}}
    """.trimIndent()
}
