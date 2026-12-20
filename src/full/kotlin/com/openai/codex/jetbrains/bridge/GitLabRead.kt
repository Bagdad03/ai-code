package com.openai.codex.jetbrains.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@ConsistentCopyVisibility
internal data class GitLabTarget private constructor(
    val host: String,
    val projectPath: String,
    val iid: Long?,
    val branch: String?,
) {
    private val projectUrl: String get() = "https://$host/$projectPath"
    val url: String get() = iid?.let(::mergeRequestUrl) ?: projectUrl

    fun toJson(): JsonObject = buildJsonObject {
        put("url", url)
        put("branch", branch?.let(::JsonPrimitive) ?: JsonNull)
    }

    internal fun mergeRequestUrl(number: Long): String = "$projectUrl/-/merge_requests/$number"

    companion object {
        private val projectSegment = Regex("[A-Za-z0-9._-]{1,255}")
        private val dnsName = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")
        private val scp = Regex("(?:[A-Za-z0-9._-]+@)?([A-Za-z0-9.-]+):([^/].+)")
        private val forbiddenBranchChars = " ~^:?*[\\"
        private const val MR_PATH = "/-/merge_requests/"

        fun fromMergeRequestUrl(value: String): GitLabTarget? {
            val uri = address(value) ?: return null
            val host = httpsHost(uri) ?: return null
            val path = uri.rawPath.removePrefix("/")
            val iid = path.substringAfter(MR_PATH, "").takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                ?.toLongOrNull()?.takeIf { it > 0 } ?: return null
            val project = projectPath(path.substringBefore(MR_PATH)) ?: return null
            return GitLabTarget(host, project, iid, null)
        }

        fun parseResolved(arguments: JsonObject): GitLabTarget? {
            val url = arguments.text("url") ?: return null
            val branch = arguments["branch"].takeUnless { it == JsonNull }
            if (branch == null) return fromMergeRequestUrl(url)
            val value = arguments.text("branch")?.let(::branchName) ?: return null
            val uri = address(url) ?: return null
            val host = httpsHost(uri) ?: return null
            return GitLabTarget(host, projectPath(uri.rawPath.removePrefix("/")) ?: return null, null, value)
        }

        fun fromRemote(remote: String, branch: String): GitLabTarget? {
            val current = branchName(branch) ?: return null
            val match = scp.matchEntire(remote.takeIf { it.length <= 2048 } ?: return null)
            val host: String
            val path: String
            if (match != null) {
                host = hostName(match.groupValues[1]) ?: return null
                path = match.groupValues[2]
            } else {
                val uri = address(remote) ?: return null
                host = when (uri.scheme?.lowercase()) {
                    "https" -> httpsHost(uri) ?: return null
                    "ssh" -> {
                        if (uri.rawUserInfo?.contains(':') == true) return null
                        hostName(uri.host) ?: return null
                    }
                    else -> return null
                }
                path = uri.rawPath.removePrefix("/")
            }
            val project = projectPath(path.removeSuffix(".git")) ?: return null
            return GitLabTarget(host, project, null, current)
        }

        private fun address(value: String): URI? = value.takeIf { it.length in 1..2048 }?.let(::parseUri)
            ?.takeIf { it.isAbsolute && !it.isOpaque && it.rawQuery == null && it.rawFragment == null }

        private fun httpsHost(uri: URI): String? =
            if (uri.scheme.equals("https", true) && uri.rawUserInfo == null && uri.port in listOf(-1, 443)) hostName(uri.host) else null

        internal fun hostName(host: String?): String? {
            val name = host?.lowercase() ?: return null
            if (name.length > 253 || name == "localhost" || name.all { it.isDigit() || it == '.' }) return null
            return name.takeIf { it.split('.').all(dnsName::matches) }
        }

        private fun projectPath(value: String): String? {
            val segments = value.split('/')
            return value.takeIf { segments.size >= 2 && segments.all { projectSegment.matches(it) && it !in setOf(".", "..", "-") } }
        }

        private fun branchName(value: String): String? {
            val name = value.removePrefix("refs/heads/")
            return name.takeIf { it.length in 1..1024 && it != "HEAD" && it.none { c -> c.isISOControl() || c in forbiddenBranchChars } }
        }
    }
}

/** Reads only a canonical GitLab resource carried by an approved App Server request. */
internal class GitLabRead(
    private val tokenForHost: (String) -> String?,
    private val environment: Map<String, String> = System.getenv(),
    private val workspaceRoot: Path? = null,
) {
    fun read(target: GitLabTarget, isPending: () -> Boolean): GitReadResult = try {
        val budget = ReadBudget(isPending)
        budget.check()
        val proxy = requiredProxy(environment)
        val proxyHost = environment["AI_CODE_GITLAB_PROXY_HOST"]
        if (proxyHost != null && !proxyHost.equals(target.host, true)) {
            reject("The configured GitLab proxy is bound to a different host.")
        }
        val glab = findGlab(environment, workspaceRoot?.toRealPath())
        if (glab == null) {
            javaRead(target, proxy, budget)
        } else {
            if (proxyHost == null) reject("Set AI_CODE_GITLAB_PROXY_HOST to the exact GitLab origin allowed by the proxy.")
            glabRead(target, glab, proxy, budget)
        }
    } catch (error: GitLabReadFailure) {
        GitReadResult(false, checkNotNull(error.message))
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        GitReadResult(false, "GitLab reading was cancelled.")
    } catch (_: IOException) {
        GitReadResult(false, "GitLab could not be reached through the required proxy.")
    } catch (_: RuntimeException) {
        GitReadResult(false, "GitLab reading failed.")
    }

    private fun readJson(target: GitLabTarget, budget: ReadBudget, get: (URI) -> String): GitReadResult =
        readGitLabTarget(target) { uri ->
            budget.check()
            val body = get(uri)
            try {
                Json.parseToJsonElement(body)
            } catch (_: IllegalArgumentException) {
                reject("GitLab returned an invalid JSON response.")
            }
        }.also { budget.check() }

    private fun javaRead(target: GitLabTarget, proxy: URI, budget: ReadBudget): GitReadResult {
        budget.check()
        val token = tokenForHost(target.host)?.takeIf(::validGitLabToken)
            ?: reject("Configure a GitLab read token for this host in IDEA.")
        val proxyAddress = InetSocketAddress.createUnresolved(proxy.host, proxy.port)
        val client = HttpClient.newBuilder()
            .proxy(ProxySelector.of(proxyAddress))
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5))
            .build()
        try {
            return readJson(target, budget) { uri ->
                val request = HttpRequest.newBuilder(uri).timeout(budget.remaining())
                    .header("Accept", "application/json")
                    .header("PRIVATE-TOKEN", token)
                    .GET().build()
                val response = budget.await(client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()))
                response.body().use { body ->
                    when (response.statusCode()) {
                        in 300..399 -> reject("GitLab redirects are disabled for authenticated reads.")
                        401, 403 -> reject("GitLab rejected the configured read credential or resource access.")
                        404 -> reject("GitLab did not find the requested resource or hid it from this credential.")
                        in 200..299 -> budget.read(body)
                        else -> reject("GitLab returned HTTP ${response.statusCode()}.")
                    }
                }
            }
        } finally {
            client.shutdownNow()
        }
    }

    internal fun glabRead(
        target: GitLabTarget,
        executable: Path,
        proxy: URI,
        budget: ReadBudget,
        requireDirectConnection: Boolean = false,
        execute: (Path, Path, List<String>, Map<String, String>, ReadBudget) -> String = ::runGlab,
    ): GitReadResult {
        val selected = glabEnvironment(target, proxy, environment)
        val base = selected - glabHostCredentials - "GITLAB_HOST"
        val directory = Files.createTempDirectory("ai-code-glab-")
        val config = directory.resolve("config.yml")
        try {
            val isolated = base - "GLAB_CONFIG_DIR" + ("GLAB_CONFIG_DIR" to directory.toString())
            val version = execute(executable, directory, listOf("version"), isolated, budget)
            val match = GLAB_VERSION.find(version) ?: reject("Could not check the installed glab version.")
            val major = match.groupValues[1].toIntOrNull() ?: 0
            val minor = match.groupValues[2].toIntOrNull() ?: 0
            if (major < 1 || (major == 1 && minor < 128)) {
                reject("GitLab reading requires glab 1.128 or later to enforce the configured proxy.")
            }

            val environmentToken = listOf("GITLAB_TOKEN", "GITLAB_ACCESS_TOKEN", "OAUTH_TOKEN")
                .firstOrNull { !selected[it].isNullOrEmpty() }
            val credential = if (environmentToken != null) {
                GlabCredential(checkNotNull(selected[environmentToken]), selected["GLAB_IS_OAUTH2"] == "true" || environmentToken == "OAUTH_TOKEN")
            } else {
                val configPath = base["GLAB_CONFIG_DIR"]?.let { Path.of(it).resolve("config.yml") }
                    ?: Path.of(execute(executable, directory, listOf("config", "path"), base, budget).trim())
                val profile = savedGlabProfile(configPath, target.host, workspaceRoot)
                if (requireDirectConnection && profile.hasProxy) {
                    reject("This glab login uses a configured proxy. Use Bundled Codex with the managed GitLab proxy.")
                }
                val token = if (profile.keyring || profile.token == null) {
                    // This local lookup has no other hosts or global credentials to fall back to.
                    writeGlabProfile(config, target.host, proxy, useKeyring = true)
                    execute(executable, directory, listOf("config", "get", "token", "--host", target.host), isolated, budget).trim()
                        .ifEmpty { profile.token.orEmpty() }
                } else profile.token
                GlabCredential(token, profile.oauth)
            }
            if (!validGitLabToken(credential.token)) reject("No usable glab credential is configured for this GitLab host.")

            // A private credential profile cannot import the saved proxy, custom header commands, or rotating OAuth refresh token.
            val profileHost = "ai-code-${UUID.randomUUID()}.invalid"
            writeGlabProfile(config, profileHost, proxy, useKeyring = false)
            val child = isolated + mapOf(
                "GITLAB_HOST" to profileHost,
                "GITLAB_TOKEN" to credential.token,
                "GLAB_IS_OAUTH2" to credential.oauth.toString(),
            )
            return readJson(target, budget) { uri ->
                execute(executable, directory, listOf("api", "--method", "GET", "--hostname", profileHost, "--", uri.toASCIIString()), child, budget)
            }
        } finally {
            // glab also creates aliases.yml and config.lock next to the temporary profile.
            Files.walk(directory).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }

    private fun runGlab(executable: Path, directory: Path, args: List<String>, childEnvironment: Map<String, String>, budget: ReadBudget): String {
        budget.check()
        val process = ProcessBuilder(listOf(executable.toString()) + args)
            .directory(directory.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply {
                environment().clear()
                environment().putAll(childEnvironment)
            }.start()
        val input = process.inputStream
        try {
            process.outputStream.close()
            val output = budget.read(input)
            while (!process.waitFor(50, TimeUnit.MILLISECONDS)) budget.check()
            if (process.exitValue() != 0) reject("glab could not read this GitLab resource through the required proxy.")
            return output
        } finally {
            if (process.isAlive) {
                process.descendants().use { descendants -> descendants.forEach { it.destroyForcibly() } }
                process.destroyForcibly()
            }
            input.close()
        }
    }
}

private val GLAB_VERSION = Regex("""(?m)^glab(?: version)? (\d+)\.(\d+)\.(\d+)\b""")
internal val inheritedProxies = setOf("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "GLAB_PROXY", "PROXY", "GIT_HTTP_PROXY", "GIT_HTTPS_PROXY")
private val glabRequiredEnvironment = setOf(
    "HOME", "USERPROFILE", "HOMEDRIVE", "HOMEPATH", "APPDATA", "LOCALAPPDATA", "SYSTEMROOT", "WINDIR",
    "SYSTEMDRIVE", "TEMP", "TMP", "TMPDIR", "LANG", "LC_ALL", "XDG_CONFIG_HOME", "XDG_CONFIG_DIRS",
    "XDG_STATE_HOME", "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS", "GLAB_CONFIG_DIR", "SSL_CERT_FILE", "SSL_CERT_DIR",
)
private val glabHostCredentials = setOf("GITLAB_TOKEN", "GITLAB_ACCESS_TOKEN", "OAUTH_TOKEN", "GLAB_IS_OAUTH2")
private data class GlabCredential(val token: String, val oauth: Boolean)
private data class GlabProfile(val token: String?, val oauth: Boolean, val keyring: Boolean, val hasProxy: Boolean)

private fun validGitLabToken(token: String): Boolean = token.length in 1..4096 && token.all { it.code in 33..126 }

private fun savedGlabProfile(config: Path, host: String, workspaceRoot: Path?): GlabProfile {
    if (!config.isAbsolute || config.toString().startsWith("\\\\")) reject("The glab user configuration must be a local file.")
    val source = if (Files.isRegularFile(config)) config.toRealPath() else reject("No glab configuration is available for this GitLab host.")
    if (workspaceRoot != null && source.startsWith(workspaceRoot.toRealPath())) {
        reject("Use glab authentication configured outside the IDEA workspace.")
    }
    val bytes = Files.newInputStream(source).use { it.readNBytes(1024 * 1024 + 1) }
    if (bytes.size > 1024 * 1024) reject("The glab user configuration is too large.")
    val settings = LoadSettings.builder().setAllowDuplicateKeys(false).setMaxAliasesForCollections(0).setCodePointLimit(1024 * 1024).build()
    val root = try {
        Load(settings).loadFromString(bytes.toString(Charsets.UTF_8)) as? Map<*, *>
    } catch (_: org.snakeyaml.engine.v2.exceptions.YamlEngineException) {
        reject("Could not read the glab login configuration.")
    } ?: reject("Could not read the glab login configuration.")
    val hosts = root["hosts"] as? Map<*, *>
    val profile = hosts?.get(host) as? Map<*, *>
        ?: reject("No glab credentials are configured for this GitLab host. Run glab auth login --hostname $host.")
    val token = (profile["token"] as? String)?.takeIf(String::isNotEmpty)
    val hasProxy = listOf(root["proxy"], profile["proxy"]).any { it != null && it.toString().isNotBlank() }
    return GlabProfile(token, profile["is_oauth2"].toString() == "true", profile["use_keyring"].toString() == "true", hasProxy)
}

private fun writeGlabProfile(config: Path, host: String, proxy: URI, useKeyring: Boolean) {
    // JSON is a YAML subset. Only fixed values are persisted, with no inherited profile data or credential material.
    val document = buildJsonObject {
        put("host", host)
        put("hosts", buildJsonObject {
            put(host, buildJsonObject {
                put("proxy", proxy.toASCIIString())
                put("api_protocol", "https")
                put("skip_tls_verify", "false")
                put("use_keyring", useKeyring.toString())
            })
        })
    }
    if (!Files.exists(config) && "posix" in config.fileSystem.supportedFileAttributeViews()) {
        Files.createFile(config, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    }
    Files.writeString(config, document.toString())
}

internal fun checkGitLabNetworkAccess(environment: Map<String, String>) {
    for (name in listOf("CODEX_SANDBOX_NETWORK_DISABLED", "AI_CODE_NETWORK_DISABLED")) {
        if (environment.any { (key, value) -> key.equals(name, true) && value.isNotBlank() && value.trim().lowercase() !in setOf("0", "false", "no") }) {
            reject("Network access is disabled in this IDEA process.")
        }
    }
}

private fun requiredProxy(environment: Map<String, String>): URI {
    checkGitLabNetworkAccess(environment)
    val proxy = environment["AI_CODE_GITLAB_PROXY_URL"]?.let(::parseProxy)
        ?: reject("An organization-managed GitLab proxy must be configured for this IDEA process.")
    for ((name, value) in environment) {
        if (name.uppercase() in inheritedProxies && value.isNotBlank() && parseProxy(value) != proxy) {
            reject("The configured GitLab proxy would replace an inherited network proxy or restriction.")
        }
    }
    return proxy
}

private fun parseProxy(value: String): URI? {
    val address = parseUri(value) ?: return null
    val host = address.host?.lowercase() ?: return null
    if (!address.scheme.equals("http", true) || address.port !in 1..65535 || address.port == 9 || address.rawUserInfo != null ||
        address.rawPath !in setOf("", "/") || address.rawQuery != null || address.rawFragment != null) return null
    return URI("http", null, host, address.port, null, null, null)
}

internal fun glabEnvironment(target: GitLabTarget, proxy: URI, inherited: Map<String, String>): Map<String, String> {
    val selectedHost = inherited.entries.firstOrNull { it.key.equals("GITLAB_HOST", true) }?.value
    val authHost = selectedHost?.removePrefix("https://")?.removeSuffix("/")
    val credentials = if (authHost.equals(target.host, true)) {
        inherited.filterKeys { it.uppercase() in glabHostCredentials }.mapKeys { it.key.uppercase() } + ("GITLAB_HOST" to target.host)
    } else emptyMap()
    return inherited.filterKeys { it.uppercase() in glabRequiredEnvironment }.mapKeys { it.key.uppercase() } + credentials + mapOf(
        "PATH" to "",
        // All glab transports and its OAuth helper must use the same mandatory gateway.
        "GLAB_PROXY" to proxy.toASCIIString(), "HTTP_PROXY" to proxy.toASCIIString(),
        "HTTPS_PROXY" to proxy.toASCIIString(), "ALL_PROXY" to proxy.toASCIIString(),
        "GLAB_API_PROTOCOL" to "https", "GITLAB_API_HOST" to target.host, "GLAB_SKIP_TLS_VERIFY" to "false",
        "GLAB_CHECK_UPDATE" to "false", "GLAB_NO_PROMPT" to "true", "GLAB_PAGER" to "cat",
        "GLAB_SEND_TELEMETRY" to "false", "GLAB_COLOR" to "never", "GLAB_ENABLE_CI_AUTOLOGIN" to "false",
        "GLAB_DEBUG" to "false", "GLAB_DEBUG_HTTP" to "false", "GLAB_NOTIFY_SKILL_UPDATES" to "false", "GLAB_SHOW_WHATS_NEW" to "false",
    )
}

internal fun findGlab(environment: Map<String, String>, workspace: Path?): Path? {
    val path = environment.entries.firstOrNull { it.key.equals("PATH", true) }?.value ?: return null
    val executable = if (System.getProperty("os.name").startsWith("Windows", true)) "glab.exe" else "glab"
    return path.split(java.io.File.pathSeparatorChar).asSequence()
        .mapNotNull { runCatching { Path.of(it.trim().removeSurrounding("\"")) }.getOrNull() }
        .filter(Path::isAbsolute)
        .map { it.resolve(executable) }
        .filter { Files.isRegularFile(it) && Files.isExecutable(it) }
        .mapNotNull { runCatching { it.toRealPath() }.getOrNull() }
        .firstOrNull { workspace == null || !it.startsWith(workspace) }
}

internal class ReadBudget(private val isPending: () -> Boolean) {
    private val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()

    fun check() {
        if (!isPending() || Thread.currentThread().isInterrupted) reject("GitLab reading was cancelled.")
        remaining()
    }

    fun remaining(): Duration {
        val nanos = deadline - System.nanoTime()
        if (nanos <= 0) reject("GitLab reading timed out.")
        return Duration.ofNanos(nanos)
    }

    fun <T> await(future: Future<T>): T {
        try {
            while (true) {
                check()
                try {
                    return future.get(minOf(remaining().toNanos(), TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)
                } catch (_: TimeoutException) {
                    continue
                } catch (error: ExecutionException) {
                    val cause = error.cause
                    if (cause is GitLabReadFailure) throw cause
                    if (cause is IOException) throw cause
                    reject("GitLab reading failed.")
                }
            }
        } finally {
            if (!future.isDone) future.cancel(true)
        }
    }

    fun read(stream: InputStream): String = await(startRead(stream))

    fun startRead(stream: InputStream): Future<String> {
        val task = FutureTask {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                if (output.size() + count > 2 * 1024 * 1024) reject("The GitLab response exceeds 2 MiB.")
                output.write(buffer, 0, count)
            }
            output.toString(Charsets.UTF_8)
        }
        Thread.ofVirtual().start(task)
        return task
    }
}

internal fun readGitLabTarget(target: GitLabTarget, get: (URI) -> JsonElement): GitReadResult {
    val result = GitLabOutput()
    val base = "https://${target.host}/api/v4/projects/${encodeGitLabValue(target.projectPath)}/merge_requests"
    val iid = target.iid
    if (iid == null) {
        val branch = checkNotNull(target.branch)
        result.line("Open merge requests for $branch")
        var matches = 0
        forEachGitLabPage("$base?state=opened&scope=all&source_branch=${encodeGitLabValue(branch)}", get, result) { page ->
            for (entry in page) {
                val mergeRequest = entry as? JsonObject ?: reject("GitLab returned an invalid merge request list.")
                val number = mergeRequest.number("iid")?.takeIf { it > 0 } ?: reject("GitLab returned an invalid merge request number.")
                result.line("!$number ${mergeRequest.text("title").orEmpty()} (${target.mergeRequestUrl(number)})")
                matches++
                if (result.truncated) break
            }
        }
        if (matches == 0) result.line("No open merge requests found.")
    } else {
        val mergeRequest = get(URI("$base/$iid")) as? JsonObject ?: reject("GitLab returned invalid merge request details.")
        if (mergeRequest.number("iid") != iid) reject("GitLab returned a different merge request.")
        result.line("Merge request !$iid ${mergeRequest.text("title").orEmpty()}")
        result.line(target.url)
        mergeRequest.text("state")?.let { result.line("State: $it") }
        val source = mergeRequest.text("source_branch")
        val destination = mergeRequest.text("target_branch")
        if (source != null && destination != null) result.line("Branches: $source -> $destination")
        mergeRequest.text("description")?.takeIf(String::isNotBlank)?.let { result.line(it, 8192) }
        result.line("\nUnresolved review threads")
        var threads = 0
        forEachGitLabPage("$base/$iid/discussions", get, result) { page ->
            for (entry in page) {
                val discussion = entry as? JsonObject ?: reject("GitLab returned an invalid discussion.")
                val notes = (discussion["notes"] as? JsonArray)?.mapNotNull { it as? JsonObject }
                    ?: reject("GitLab returned invalid discussion notes.")
                if (notes.none { it.flag("resolvable") == true && it.flag("resolved") == false }) continue
                threads++
                result.line("Thread $threads")
                for (note in notes) {
                    val position = note["position"] as? JsonObject
                    val path = position?.text("new_path") ?: position?.text("old_path")
                    val line = position?.number("new_line") ?: position?.number("old_line")
                    if (path != null) result.line(path + (line?.let { ":$it" } ?: ""))
                    val author = (note["author"] as? JsonObject)?.text("username")
                    if (author != null) result.line("@$author")
                    note.text("body")?.let { result.line(it, 8192) }
                    if (result.truncated) break
                }
                if (result.truncated) break
            }
        }
        if (threads == 0 && !result.truncated) result.line("No unresolved review threads found.")
    }
    return GitReadResult(true, result.finish())
}

private fun forEachGitLabPage(endpoint: String, get: (URI) -> JsonElement, output: GitLabOutput, consume: (JsonArray) -> Unit) {
    val separator = if ('?' in endpoint) '&' else '?'
    for (page in 1..10) {
        if (output.truncated) return
        val entries = get(URI("$endpoint${separator}per_page=50&page=$page")) as? JsonArray
            ?: reject("GitLab returned an invalid page of results.")
        consume(entries)
        if (entries.size < 50) return
    }
    output.markTruncated()
}

private class GitLabOutput {
    private val text = StringBuilder()
    var truncated = false
        private set

    fun line(value: String, fieldLimit: Int = 1024) {
        val remaining = 64 * 1024 - text.length
        val fieldTruncated = value.length > fieldLimit
        val count = minOf(value.length, fieldLimit, remaining)
        val safeCount = if (count < value.length && count > 0 && value[count - 1].isHighSurrogate()) count - 1 else count
        for (index in 0 until safeCount) {
            val char = value[index]
            if (!char.isISOControl() || char in "\r\n\t") text.append(char)
        }
        if (remaining <= count) truncated = true else text.append('\n')
        if (fieldTruncated && !truncated && text.length <= 64 * 1024 - 20) text.append("[Field truncated.]\n")
    }

    fun markTruncated() { truncated = true }

    fun finish(): String = text.toString().trimEnd() + if (truncated) "\n\n[GitLab result truncated.]" else ""
}

private fun encodeGitLabValue(value: String) = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")

private fun parseUri(value: String): URI? = runCatching { URI(value) }.getOrNull()

private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.number(name: String): Long? = (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
private fun JsonObject.flag(name: String): Boolean? = (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

internal class GitLabReadFailure(message: String) : IOException(message)
private fun reject(message: String): Nothing = throw GitLabReadFailure(message)
