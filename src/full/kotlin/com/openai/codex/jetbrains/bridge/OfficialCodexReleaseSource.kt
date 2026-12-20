package com.openai.codex.jetbrains.bridge

import com.intellij.util.net.HttpConfigurable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.serialization.json.*

internal data class OfficialCodexRelease(val version: String, val size: Long, val sha256: String) {
    init {
        require(OFFICIAL_CODEX_VERSION.matches(version))
        require(size in 1..512L * 1024 * 1024)
        require(Regex("[0-9a-f]{64}").matches(sha256))
    }
}

internal val OFFICIAL_CODEX_VERSION = Regex("(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})")

internal interface OfficialCodexReleaseSource {
    fun latest(): OfficialCodexRelease
    fun download(release: OfficialCodexRelease): InputStream
}

internal class GitHubCodexReleaseSource : OfficialCodexReleaseSource {
    override fun latest(): OfficialCodexRelease =
        get(LATEST, "application/vnd.github+json").use { input ->
            val bytes = input.readNBytes(2 * 1024 * 1024 + 1)
            if (bytes.size > 2 * 1024 * 1024) throw IOException("GitHub release metadata is too large")
            parseRelease(bytes.decodeToString())
        }

    override fun download(release: OfficialCodexRelease): InputStream =
        get(downloadUri(release.version), "application/octet-stream")

    private fun get(start: URI, accept: String): InputStream {
        var uri = start
        repeat(5) {
            val connection = HttpConfigurable.getInstance().openHttpConnection(uri.toString())
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 10_000
                connection.readTimeout = 20_000
                connection.setRequestProperty("Accept", accept)
                connection.setRequestProperty("User-Agent", "AI-Code-IDEA")
                when (val status = connection.responseCode) {
                    HttpURLConnection.HTTP_OK -> {
                        val input = connection.inputStream
                        return object : FilterInputStream(input) {
                            override fun close() {
                                try {
                                    super.close()
                                } finally {
                                    connection.disconnect()
                                }
                            }
                        }
                    }
                    301, 302, 303, 307, 308 -> {
                        val location = connection.getHeaderField("Location") ?: throw IOException("Missing release redirect")
                        val next = uri.resolve(location)
                        if (start == LATEST || next.scheme != "https" || next.userInfo != null ||
                            next.port !in listOf(-1, 443) || next.host != "release-assets.githubusercontent.com"
                        ) throw IOException("Unexpected GitHub release redirect")
                        uri = next
                    }
                    else -> throw IOException("GitHub returned HTTP $status for the Codex release")
                }
            } catch (error: Exception) {
                connection.disconnect()
                throw error
            }
            connection.disconnect()
        }
        throw IOException("Too many GitHub release redirects")
    }

    companion object {
        const val TARGET = "x86_64-pc-windows-msvc"
        private const val ASSET = "codex-package-$TARGET.tar.gz"
        private val LATEST = URI("https://api.github.com/repos/openai/codex/releases/latest")

        private fun downloadUri(version: String) = URI("https://github.com/openai/codex/releases/download/rust-v$version/$ASSET")

        internal fun parseRelease(body: String): OfficialCodexRelease {
            try {
                val release = Json.parseToJsonElement(body).jsonObject
                val tag = release.getValue("tag_name").jsonPrimitive.content
                require(tag.startsWith("rust-v"))
                val version = tag.removePrefix("rust-v")
                require(release["draft"] == JsonPrimitive(false) && release["prerelease"] == JsonPrimitive(false))
                val asset = release.getValue("assets").jsonArray.map { it.jsonObject }
                    .single { it["name"] == JsonPrimitive(ASSET) }
                require(asset["state"] == JsonPrimitive("uploaded"))
                require(asset["browser_download_url"] == JsonPrimitive(downloadUri(version).toString()))
                val digest = asset.getValue("digest").jsonPrimitive.content
                require(digest.startsWith("sha256:"))
                return OfficialCodexRelease(version, asset.getValue("size").jsonPrimitive.long, digest.removePrefix("sha256:"))
            } catch (error: RuntimeException) {
                throw IOException("GitHub did not publish valid metadata for the stable Windows x64 Codex package", error)
            }
        }
    }
}
