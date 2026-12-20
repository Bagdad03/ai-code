package com.openai.codex.jetbrains.terminal

import com.intellij.openapi.editor.impl.DocumentImpl
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class EditorSelectionPublisherTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `publishes exact editor text and an inclusive one-based range`() {
        val root = temporaryFolder.newFolder("project").toPath()
        val file = root.resolve("src").resolve("Example.kt")
        val document = DocumentImpl("before\n\tval word = \"Привет\"\nnext")
        val selectedText = "\tval word = \"Привет\"\n"
        val start = document.getLineStartOffset(1)
        val end = document.getLineStartOffset(2)
        val selection = requireNotNull(captureEditorSelection(root, file, document, start, end))
        val destination = selectionFile("first-tab")

        EditorSelectionPublisher().use { publisher ->
            publisher.publish(destination, selection)

            val json = readSnapshot(destination)
            assertEquals(JsonPrimitive("src/Example.kt"), json["path"])
            assertEquals(JsonPrimitive(2), json["startLine"])
            assertEquals(JsonPrimitive(2), json["endLine"])
            assertEquals(JsonPrimitive(selectedText), json["text"])
            assertFalse(Files.exists(file))
            Files.list(destination.parent).use { entries -> assertEquals(listOf(destination), entries.toList()) }
        }
        assertFalse(Files.exists(destination))
    }

    @Test
    fun `only the selected tab receives context and returning keeps the same selection id`() {
        val first = selectionFile("first-tab")
        val second = selectionFile("second-tab")
        val selection = EditorSelection("Example.kt", 0, 5, 1, 1, "hello")

        EditorSelectionPublisher().use { publisher ->
            publisher.publish(first, selection)
            val id = readSnapshot(first).getValue("id")

            publisher.publish(second, selection)
            assertFalse(Files.exists(first))
            assertEquals(id, readSnapshot(second)["id"])

            publisher.publish(null, selection)
            assertFalse(Files.exists(second))

            publisher.publish(first, selection)
            assertEquals(id, readSnapshot(first)["id"])
        }
    }

    @Test
    fun `updates same selection text without resetting dismissal and issues a new id after clearing`() {
        val destination = selectionFile("tab")
        val selection = EditorSelection("Example.kt", 0, 5, 1, 1, "hello")

        EditorSelectionPublisher().use { publisher ->
            publisher.publish(destination, selection)
            val id = readSnapshot(destination).getValue("id")

            publisher.publish(destination, selection.copy(text = "there"))
            val updated = readSnapshot(destination)
            assertEquals(id, updated["id"])
            assertEquals(JsonPrimitive("there"), updated["text"])

            publisher.publish(destination, null)
            assertFalse(Files.exists(destination))
            publisher.publish(destination, selection)
            assertNotEquals(id, readSnapshot(destination)["id"])

            publisher.close()
            publisher.publish(destination, selection)
            assertFalse(Files.exists(destination))
        }
    }

    @Test
    fun `declines empty invalid and out-of-project selections`() {
        val root = temporaryFolder.newFolder("project").toPath()
        val outside = root.resolve("..").resolve("Elsewhere.kt")
        val inside = root.resolve("Main.kt")
        val document = DocumentImpl("data")

        assertNull(captureEditorSelection(root, outside, document, 0, 3))
        assertNull(captureEditorSelection(root, root, document, 0, 3))
        assertNull(captureEditorSelection(root, inside, document, 1, 1))
        assertNull(captureEditorSelection(root, inside, document, 0, 5))
        assertTrue(captureEditorSelection(root, inside, document, 0, 4) != null)
    }

    private fun selectionFile(tab: String): Path = temporaryFolder.newFolder(tab).toPath().resolve("editor-selection.json")

    private fun readSnapshot(file: Path): JsonObject = Json.parseToJsonElement(Files.readString(file)).jsonObject
}
