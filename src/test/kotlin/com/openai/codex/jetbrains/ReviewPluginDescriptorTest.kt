package com.openai.codex.jetbrains

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.xml.parsers.DocumentBuilderFactory

class ReviewPluginDescriptorTest {
    @Test
    fun `IDE settings expose an application-wide AI Code page`() {
        val document = requireNotNull(javaClass.getResourceAsStream("/META-INF/plugin.xml")).use {
            DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it)
        }
        val pages = document.getElementsByTagName("applicationConfigurable")
        assertTrue("AI Code settings page is missing", (0 until pages.length).any {
            val attributes = pages.item(it).attributes
            attributes.getNamedItem("id")?.nodeValue == "dev.codexreview.cli.settings" &&
                attributes.getNamedItem("displayName")?.nodeValue == "AI Code"
        })
    }

    @Test
    fun `main toolbar registers the launcher while mode selection belongs to each tab`() {
        val document = requireNotNull(javaClass.getResourceAsStream("/META-INF/plugin.xml")).use {
            DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it)
        }
        val root = document.documentElement
        assertEquals("dev.codexreview.cli", root.getElementsByTagName("id").item(0).textContent)
        assertEquals("AI Code", root.getElementsByTagName("name").item(0).textContent)

        val launcher = document.getElementsByTagName("action").item(0)
        assertEquals("CodexReview.OpenTerminal", launcher.attributes.getNamedItem("id").nodeValue)
        assertEquals("AI Code", launcher.attributes.getNamedItem("text").nodeValue)
        val actions = document.getElementsByTagName("action")
        assertFalse((0 until actions.length).any {
            actions.item(it).attributes.getNamedItem("id")?.nodeValue == "CodexReview.Mode"
        })
    }
}
