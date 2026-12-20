package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class HttpsDocumentExtractorTest {
    @Test
    fun `preserves Markdown from a signed attachment with an octet-stream content type`() {
        val source = "# Заголовок\n\n- Текст\n"
        val result = extract("application/octet-stream", "https://files.example/attachment/guide.MD?token=private", "\uFEFF$source".encodeToByteArray())

        assertTrue(result.detail, result.success)
        assertEquals(source, result.detail)
    }

    @Test
    fun `decodes plain text using its declared charset`() {
        val source = "Привет\r\nТекст"
        val result = extract("text/plain; charset=\"windows-1251\"", "https://files.example/readme", source.toByteArray(charset("windows-1251")))

        assertTrue(result.detail, result.success)
        assertEquals(source, result.detail)
    }

    @Test
    fun `extracts selectable PDF text from the document`() {
        val result = extract("application/pdf", "https://files.example/document", samplePdf())

        assertTrue(result.detail, result.success)
        assertEquals("Selectable PDF text", result.detail.trim())
    }

    @Test
    fun `keeps HTML headings and useful link text while excluding inactive HTML`() {
        val source = """
            <!doctype html><meta charset="utf-8"><style>STYLE_CONTENT</style>
            <script>SCRIPT_CONTENT</script><main><h1>Памятка</h1>
            <p>Read <a href="/guide?token=private#usage">the guide</a>.</p>
            <template>TEMPLATE_CONTENT</template><noscript>INACTIVE_CONTENT</noscript>
            <div hidden>HIDDEN_CONTENT</div><div aria-hidden="true">ARIA_HIDDEN_CONTENT</div>
            <p><img src="https://files.example/image" alt="Diagram label"></p></main>
        """.trimIndent().encodeToByteArray()
        val result = extract("text/html", "https://files.example/manual/index.html?auth=private", source)

        assertTrue(result.detail, result.success)
        assertTrue(result.detail, result.detail.lines().any { it.endsWith("Памятка") })
        assertTrue(result.detail, result.detail.contains("Read the guide"))
        assertTrue(result.detail, result.detail.contains("https://files.example/guide#usage"))
        assertTrue(result.detail, result.detail.contains("Diagram label"))
        assertFalse(result.detail, result.detail.contains("_CONTENT"))
        assertFalse(result.detail, result.detail.contains("private"))
    }

    @Test
    fun `rejects invalid PDFs without returning the signed URL or parsing details`() {
        val result = extract("application/pdf", "https://files.example/document.pdf?token=private", "invalid fixture".encodeToByteArray())

        assertFalse(result.detail, result.success)
        assertTrue(result.detail, result.detail.contains("PDF"))
        assertFalse(result.detail, result.detail.contains("private"))
        assertFalse(result.detail, result.detail.contains("invalid fixture"))
    }

    @Test
    fun `rejects oversized responses and invalid base64`() {
        val oversized = extract("text/plain", "https://files.example/readme.txt", ByteArray(8 * 1024 * 1024 + 1))
        val invalid = HttpsDocumentExtractor.extract(buildJsonObject {
            put("contentType", "text/plain")
            put("url", "https://files.example/readme.txt")
            put("body", "%%%%")
        })

        assertFalse(oversized.detail, oversized.success)
        assertTrue(oversized.detail, oversized.detail.contains("8 MiB"))
        assertFalse(invalid.detail, invalid.success)
        assertTrue(invalid.detail, invalid.detail.contains("base64"))
    }

    @Test
    fun `rejects unsupported documents even if their URL has a text extension`() {
        val result = extract("application/zip", "https://files.example/not-text.txt", byteArrayOf(0x50, 0x4B, 0, 0))

        assertFalse(result.detail, result.success)
        assertTrue(result.detail, result.detail.contains("Unsupported"))
    }

    @Test
    fun `rejects binary data mislabeled as plain text`() {
        val result = extract("text/plain", "https://files.example/document.txt", byteArrayOf(0x50, 0x4B, 0, 0))

        assertFalse(result.detail, result.success)
    }

    @Test
    fun `marks HTML truncated when only the initial portion can be parsed safely`() {
        val source = "<p>First paragraph</p><!--${"x".repeat(3 * 1024 * 1024)}--><p>Second paragraph</p>"
        val result = extract("text/html", "https://files.example/docs", source.encodeToByteArray())

        assertTrue(result.detail, result.success)
        assertTrue(result.detail, result.detail.contains("First paragraph"))
        assertFalse(result.detail, result.detail.contains("Second paragraph"))
        assertTrue(result.detail, result.detail.contains("truncated"))
    }

    @Test
    fun `marks a document result truncated when the text exceeds the output budget`() {
        val result = extract("text/plain", "https://files.example/readme.txt", "x".repeat(200_000).encodeToByteArray())

        assertTrue(result.detail, result.success)
        assertTrue(result.detail.length < 200_000)
        assertTrue(result.detail.contains("truncated"))
    }

    private fun extract(contentType: String, url: String, body: ByteArray): HttpsDocumentResult =
        HttpsDocumentExtractor.extract(buildJsonObject {
            put("contentType", contentType)
            put("url", url)
            put("body", Base64.getEncoder().encodeToString(body))
        })

    private fun samplePdf(): ByteArray {
        val pageText = "BT /F1 14 Tf 50 700 Td (Selectable PDF text) Tj ET\n"
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
            "<< /Length ${pageText.length} >>\nstream\n${pageText}endstream",
        )
        val pdf = StringBuilder("%PDF-1.4\n")
        val offsets = objects.mapIndexed { index, value ->
            pdf.length.also { pdf.append("${index + 1} 0 obj\n$value\nendobj\n") }
        }
        val xrefOffset = pdf.length
        pdf.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        for (offset in offsets) pdf.append("${offset.toString().padStart(10, '0')} 00000 n \n")
        return pdf.append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n")
            .toString().encodeToByteArray()
    }
}
