// Modified for AI Code from Codex CLI Companion by lawlielt.

package com.openai.codex.jetbrains

import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class PluginDescriptorTest {
    private val pluginXml = resource("/META-INF/plugin.xml")
    private val terminalXml = resource("/META-INF/plugin-terminal.xml")

    @Test
    fun `registers the Codex launcher in toolbar and menu`() {
        assertTrue(pluginXml.contains("com.openai.codex.jetbrains.actions.OpenCodexTerminalAction"))
        assertTrue(pluginXml.contains("group-id=\"MainToolbarRight\""))
        assertTrue(pluginXml.contains("group-id=\"ToolsMenu\""))
        assertTrue(pluginXml.contains("icon=\"/icons/aiCode.svg\""))
        resource("/icons/aiCode.svg")
        resource("/icons/aiCode_dark.svg")
    }

    @Test
    fun `registers Send to Codex in the editor popup with an icon`() {
        assertTrue(pluginXml.contains("com.openai.codex.jetbrains.actions.SendToCodexAction"))
        assertTrue(pluginXml.contains("id=\"CodexReview.SendEditorReference\""))
        assertTrue(pluginXml.contains("text=\"Send to AI Code\""))
        assertTrue(pluginXml.contains("group-id=\"EditorPopupMenu\""))
        assertFalse(pluginXml.contains("group-id=\"Floating.CodeToolbar\""))
        assertTrue(pluginXml.contains("icon=\"AllIcons.Actions.Diff\""))
    }

    @Test
    fun `fork leaves shortcuts unbound so Companion can keep its defaults`() {
        assertFalse(pluginXml.contains("<keyboard-shortcut"))
    }

    @Test
    fun `contains no discarded app-server product registrations`() {
        assertFalse(pluginXml.contains("<toolWindow"))
        assertFalse(pluginXml.contains("SendEditorContext"))
        assertFalse(pluginXml.contains("CodexToolWindowFactory"))
        assertFalse(pluginXml.contains("CodexSettingsConfigurable"))
        assertFalse(pluginXml.contains("consoleFilterProvider"))
    }

    @Test
    fun `loads the JetBrains terminal adapter only with the optional Terminal plugin`() {
        val dependencies = pluginXml.byteInputStream().use {
            DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it).getElementsByTagName("depends")
        }
        assertTrue((0 until dependencies.length).any {
            val dependency = dependencies.item(it) as Element
            dependency.textContent.trim() == "org.jetbrains.plugins.terminal" &&
                dependency.getAttribute("optional") == "true" &&
                dependency.getAttribute("config-file") == "plugin-terminal.xml"
        })
        assertTrue(terminalXml.contains("serviceImplementation=\"com.openai.codex.jetbrains.terminal.JetBrainsCodexReviewTerminalLauncher\""))
        assertTrue(terminalXml.contains("serviceInterface=\"com.openai.codex.jetbrains.terminal.CodexReviewTerminalLauncher\""))
        assertFalse(terminalXml.contains("serviceInterface=\"com.openai.codex.jetbrains.terminal.CodexTerminalLauncher\""))
    }

    private fun resource(path: String): String =
        requireNotNull(javaClass.getResource(path)) { "Missing test resource $path" }.readText()
}
