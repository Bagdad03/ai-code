package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.apache.pdfbox.contentstream.operator.Operator
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.io.MemoryUsageSetting
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.select.NodeFilter
import org.jsoup.select.NodeTraversor
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.Writer
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.Base64
import java.util.concurrent.CancellationException

internal data class HttpsDocumentResult(val success: Boolean, val detail: String)

internal object HttpsDocumentExtractor {
    private const val MAX_BODY_BYTES = 8 * 1024 * 1024
    private const val MAX_ENCODED_CHARS = (MAX_BODY_BYTES + 2) / 3 * 4
    private const val MAX_TEXT_CHARS = 64 * 1024
    private const val MAX_HTML_PARSE_BYTES = 2 * 1024 * 1024
    private const val MAX_HTML_DEPTH = 256
    private const val MAX_PDF_PAGES = 100
    private const val MAX_PDF_MEMORY_BYTES = 32L * 1024 * 1024
    private const val MAX_PDF_OPERATORS = 250_000
    private const val MAX_PDF_GLYPHS = 150_000
    private const val MAX_LINK_CHARS = 2_048

    private val charsetParameter = Regex("""(?:^|;)\s*charset\s*=\s*(?:"([^"]+)"|([^;\s]+))""", RegexOption.IGNORE_CASE)
    private val simpleFragment = Regex("[a-zA-Z0-9._~/-]{1,256}")
    private val inactiveTags = setOf("script", "style", "template", "noscript", "iframe", "object", "embed", "canvas", "svg")
    private val headingTags = setOf("h1", "h2", "h3", "h4", "h5", "h6")
    private val formTags = setOf("button", "input", "select", "textarea")

    fun extract(arguments: JsonObject): HttpsDocumentResult {
        val contentType = arguments.stringValue("contentType") ?: return failure("Missing document content type.")
        val url = arguments.stringValue("url")?.let(::httpsUri) ?: return failure("Invalid document address.")
        val encoded = arguments.stringValue("body") ?: return failure("Missing document body.")
        if (encoded.length > MAX_ENCODED_CHARS) return failure("The document exceeds 8 MiB.")
        val body = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            return failure("Invalid base64 document body.")
        }
        if (body.size > MAX_BODY_BYTES) return failure("The document exceeds 8 MiB.")
        if (body.isEmpty()) return failure("The document is empty.")
        checkCancelled()

        val fileType = documentType(contentType, url) ?: return failure("Unsupported document type. Use PDF, Markdown, HTML, or plain text.")
        if (fileType == DocumentType.PDF) return extractPdf(body)

        val charsetName = charsetParameter.find(contentType)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
        val charset = try {
            charsetName?.let(Charset::forName)
        } catch (_: IllegalArgumentException) {
            return failure("Unsupported document character encoding.")
        }
        return try {
            when (fileType) {
                DocumentType.HTML -> extractHtml(body, charset, url)
                else -> extractText(body, charset)
            }
        } catch (_: CharacterCodingException) {
            failure("The document bytes do not match its character encoding.")
        } catch (_: IOException) {
            failure("The document could not be decoded.")
        } catch (error: RuntimeException) {
            if (error is CancellationException) throw error
            failure("The document could not be parsed.")
        }
    }

    private fun documentType(contentType: String, url: URI): DocumentType? =
        when (contentType.substringBefore(';').trim().lowercase()) {
            "application/pdf", "application/x-pdf" -> DocumentType.PDF
            "text/html", "application/xhtml+xml" -> DocumentType.HTML
            "text/markdown", "text/x-markdown", "text/plain" -> DocumentType.TEXT
            "application/octet-stream", "binary/octet-stream", "" ->
                when (url.path.substringAfterLast('/').substringAfterLast('.', "").lowercase()) {
                    "pdf" -> DocumentType.PDF
                    "html", "htm", "xhtml" -> DocumentType.HTML
                    "markdown", "md", "txt", "text" -> DocumentType.TEXT
                    else -> null
                }
            else -> null
        }

    private fun extractText(body: ByteArray, declaredCharset: Charset?): HttpsDocumentResult {
        val bom = textByteOrderMarks.firstOrNull { (prefix, _) ->
            body.size >= prefix.size && prefix.indices.all { body[it] == prefix[it] }
        }
        val offset = bom?.first?.size ?: 0
        val charset = bom?.second ?: declaredCharset ?: Charsets.UTF_8
        val text = charset.newDecoder().decode(ByteBuffer.wrap(body, offset, body.size - offset))
        if ('\u0000' in text) return failure("The document contains binary data.")
        if (text.isBlank()) return failure("The document contains no text.")
        return success(text)
    }

    private fun extractHtml(body: ByteArray, charset: Charset?, url: URI): HttpsDocumentResult {
        val length = minOf(body.size, MAX_HTML_PARSE_BYTES)
        val input = object : ByteArrayInputStream(body, 0, length) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                checkCancelled()
                return super.read(bytes, offset, length)
            }
        }
        val parser = Parser.htmlParser().setMaxDepth(MAX_HTML_DEPTH)
        val document = input.use { Jsoup.parse(it, charset?.name(), withoutQuery(url), parser) }
        val output = LimitedText()
        var preformattedDepth = 0
        NodeTraversor.filter(object : NodeFilter {
            override fun head(node: Node, depth: Int): NodeFilter.FilterResult {
                checkCancelled()
                if (output.truncated) return NodeFilter.FilterResult.STOP
                when (node) {
                    is TextNode -> if (preformattedDepth > 0) output.append(node.wholeText) else output.appendInline(node.wholeText)
                    is Element -> {
                        val tag = node.normalName()
                        if (tag in inactiveTags || node.hasAttr("hidden") || node.hasAttr("inert") || node.attr("aria-hidden").equals("true", true)) {
                            return NodeFilter.FilterResult.SKIP_ENTIRELY
                        }
                        if (node.isBlock || tag == "br") output.lineBreak()
                        when {
                            tag in headingTags -> output.append("#".repeat(tag[1].digitToInt()) + " ")
                            tag == "pre" -> preformattedDepth++
                            tag == "li" -> output.append("- ")
                            tag == "img" -> output.appendInline(node.attr("alt"))
                            tag in formTags -> node.attr("aria-label")
                                .takeIf(String::isNotBlank)?.let { output.appendInline("$it ") }
                        }
                    }
                }
                return NodeFilter.FilterResult.CONTINUE
            }

            override fun tail(node: Node, depth: Int): NodeFilter.FilterResult {
                if (node is Element) {
                    val tag = node.normalName()
                    if (tag == "a") {
                        val href = node.attr("href").takeIf { it.isNotBlank() && it.length <= MAX_LINK_CHARS }
                        val link = href?.let { runCatching { url.resolve(it) }.getOrNull() }?.let(::httpsUri)
                        if (link != null) output.append(" (${withoutQuery(link)})")
                    }
                    if (tag == "pre") preformattedDepth--
                    if (tag == "td" || tag == "th") output.appendInline(" ")
                    if (node.isBlock) output.lineBreak()
                }
                return if (output.truncated) NodeFilter.FilterResult.STOP else NodeFilter.FilterResult.CONTINUE
            }
        }, document.body())
        val text = output.text.trim()
        val inputTruncated = length < body.size
        if (text.isEmpty()) {
            val limits = if (inputTruncated) " within the extraction limit" else ""
            return failure("The HTML document contains no readable text$limits.")
        }
        return success(text, inputTruncated || output.truncated)
    }

    private fun extractPdf(body: ByteArray): HttpsDocumentResult {
        val header = String(body, 0, minOf(body.size, 1024), Charsets.ISO_8859_1)
        if (!header.contains("%PDF-")) return failure("Invalid PDF document.")
        return try {
            val memory = MemoryUsageSetting.setupMainMemoryOnly(MAX_PDF_MEMORY_BYTES)
            PDDocument.load(body, "", null, null, memory).use { document ->
                checkCancelled()
                if (!document.currentAccessPermission.canExtractContent()) return failure("Extraction is restricted for this PDF.")
                val output = LimitedPdfWriter()
                val pages = document.numberOfPages
                val stripper = LimitedPdfStripper().apply {
                    endPage = MAX_PDF_PAGES
                    sortByPosition = true
                }
                var limitReached = pages > MAX_PDF_PAGES
                try {
                    stripper.writeText(document, output)
                } catch (_: PdfLimitReached) {
                    limitReached = true
                }
                val text = output.output.text.trim()
                if (text.isEmpty()) {
                    val limits = if (limitReached) " within the extraction limits" else ""
                    return failure("No selectable PDF text was found$limits. OCR is unavailable.")
                }
                success(text, limitReached)
            }
        } catch (_: InvalidPasswordException) {
            failure("The PDF requires a password.")
        } catch (_: IOException) {
            failure("The PDF is invalid or exceeds the extraction limits.")
        } catch (error: RuntimeException) {
            if (error is CancellationException) throw error
            failure("The PDF could not be parsed.")
        } catch (_: StackOverflowError) {
            failure("The PDF exceeds the nesting limit.")
        }
    }

    private class LimitedPdfWriter : Writer() {
        val output = LimitedText()

        override fun write(chars: CharArray, offset: Int, length: Int) {
            checkCancelled()
            val count = minOf(length, MAX_TEXT_CHARS - output.text.length)
            output.append(String(chars, offset, count))
            if (count < length) throw PdfLimitReached()
        }

        override fun flush() = Unit
        override fun close() = Unit
    }

    private class LimitedPdfStripper : PDFTextStripper() {
        private var operators = 0
        private var glyphs = 0

        override fun processOperator(operator: Operator, operands: MutableList<COSBase>) {
            checkCancelled()
            if (++operators > MAX_PDF_OPERATORS) throw PdfLimitReached()
            super.processOperator(operator, operands)
        }

        override fun processTextPosition(text: TextPosition) {
            checkCancelled()
            if (++glyphs > MAX_PDF_GLYPHS) throw PdfLimitReached()
            super.processTextPosition(text)
        }
    }

    private class PdfLimitReached : RuntimeException()

    private class LimitedText {
        val text = StringBuilder()
        var truncated = false
            private set

        fun append(value: CharSequence) {
            val count = minOf(value.length, MAX_TEXT_CHARS - text.length)
            text.append(value, 0, count)
            if (count < value.length) truncated = true
        }

        fun appendInline(value: String) {
            for (char in value) {
                if (char.isWhitespace() && (text.isEmpty() || text.last().isWhitespace())) continue
                if (text.length == MAX_TEXT_CHARS) {
                    truncated = true
                    return
                }
                text.append(if (char.isWhitespace()) ' ' else char)
            }
        }

        fun lineBreak() {
            if (text.lastOrNull() == ' ') text.setLength(text.length - 1)
            if (text.isNotEmpty() && text.last() != '\n') append("\n")
        }
    }

    private fun JsonObject.stringValue(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun httpsUri(value: String): URI? = runCatching { URI(value) }.getOrNull()?.let(::httpsUri)

    private fun httpsUri(uri: URI): URI? =
        uri.takeIf { it.scheme.equals("https", true) && it.host != null && it.rawUserInfo == null }

    private fun withoutQuery(uri: URI): String {
        val fragment = uri.rawFragment?.takeIf(simpleFragment::matches)?.let { "#$it" }.orEmpty()
        return "https://${uri.rawAuthority}${uri.rawPath}$fragment"
    }

    private fun checkCancelled() {
        if (Thread.currentThread().isInterrupted) throw CancellationException("Document extraction was cancelled.")
    }

    private fun success(value: CharSequence, alreadyTruncated: Boolean = false): HttpsDocumentResult {
        val count = minOf(value.length, MAX_TEXT_CHARS)
        val truncated = alreadyTruncated || count < value.length
        val safeCount = if (truncated && count > 0 && value[count - 1].isHighSurrogate()) count - 1 else count
        val marker = if (truncated) "\n\n[Document text truncated.]" else ""
        return HttpsDocumentResult(true, value.subSequence(0, safeCount).toString() + marker)
    }

    private fun failure(detail: String) = HttpsDocumentResult(false, detail)

    private enum class DocumentType { PDF, HTML, TEXT }

    private val textByteOrderMarks = listOf(
        byteArrayOf(0, 0, 0xFE.toByte(), 0xFF.toByte()) to charset("UTF-32BE"),
        byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, 0) to charset("UTF-32LE"),
        byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) to Charsets.UTF_8,
        byteArrayOf(0xFE.toByte(), 0xFF.toByte()) to Charsets.UTF_16BE,
        byteArrayOf(0xFF.toByte(), 0xFE.toByte()) to Charsets.UTF_16LE,
    )
}
