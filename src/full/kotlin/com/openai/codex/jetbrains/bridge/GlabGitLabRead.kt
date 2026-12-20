package com.openai.codex.jetbrains.bridge

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal data class GlabOutput(val exitCode: Int, val stdout: String, val stderr: String)

internal class GlabGitLabRead(
    private val root: Path,
    private val environment: Map<String, String> = System.getenv(),
    private val executable: () -> Path? = { findGlab(environment, root.toRealPath()) },
    private val execute: (Path, Path, List<String>, Map<String, String>, ReadBudget) -> GlabOutput = ::executeGlab,
) {
    fun read(target: GitLabTarget, pending: () -> Boolean): GitReadResult = try {
        val budget = ReadBudget(pending)
        budget.check()
        checkGitLabNetworkAccess(environment)
        if (environment.any { (key, value) -> key.uppercase() in PROXY_SETTINGS && value.isNotBlank() }) {
            throw GitLabReadFailure("This IDEA process requires a network proxy. Use Bundled Codex with the managed GitLab proxy.")
        }
        val glab = executable()
            ?: throw GitLabReadFailure("Install glab on IDEA's PATH and sign in with glab auth login --hostname ${target.host}.")
        // Use the login saved for the selected host, without inheriting shell or CI tokens.
        val inherited = environment.filterKeys { it.uppercase() !in GLAB_CREDENTIALS }
        val reader = GitLabRead(tokenForHost = { null }, environment = inherited, workspaceRoot = root)
        GlabOriginProxy(target.host).use { proxy ->
            reader.glabRead(target, glab, proxy.address, budget, requireDirectConnection = true) { path, dir, args, env, limit ->
                val result = execute(path, dir, args, env, limit)
                limit.check()
                if (result.exitCode != 0) throw GitLabReadFailure(glabError(target.host, result.stderr))
                result.stdout
            }
        }
    } catch (error: GitLabReadFailure) {
        GitReadResult(false, error.message.orEmpty())
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        GitReadResult(false, "GitLab reading was cancelled.")
    } catch (_: IOException) {
        GitReadResult(false, "Could not run glab to read GitLab.")
    } catch (_: IllegalArgumentException) {
        GitReadResult(false, "Could not use the installed glab configuration.")
    }

    private companion object {
        val PROXY_SETTINGS = inheritedProxies + setOf("AI_CODE_GITLAB_PROXY_URL", "AI_CODE_GITLAB_PROXY_HOST")
        val GLAB_CREDENTIALS = setOf("GITLAB_HOST", "GITLAB_TOKEN", "GITLAB_ACCESS_TOKEN", "OAUTH_TOKEN", "GLAB_IS_OAUTH2")
        val AUTH_ERROR = Regex("""(?i)\b401\b|unauthorized|authentication failed|not logged in|no token|no credentials|glab auth login""")
        val DENIED = Regex("""(?i)\b403\b|forbidden""")
        val NOT_FOUND = Regex("""(?i)\b404\b|not found""")

        fun glabError(host: String, error: String): String = when {
            AUTH_ERROR.containsMatchIn(error) -> "GitLab login is missing or expired. Run glab auth login --hostname $host."
            DENIED.containsMatchIn(error) -> "GitLab denied access to this resource."
            NOT_FOUND.containsMatchIn(error) -> "GitLab did not find the resource or denied access to it."
            else -> "glab could not read this GitLab resource. Check the connection and glab auth status --hostname $host."
        }

        fun executeGlab(
            executable: Path,
            directory: Path,
            args: List<String>,
            environment: Map<String, String>,
            budget: ReadBudget,
        ): GlabOutput {
            budget.check()
            val process = ProcessBuilder(listOf(executable.toString()) + args)
                .directory(directory.toFile())
                .apply {
                    environment().clear()
                    environment().putAll(environment)
                }.start()
            try {
                process.outputStream.close()
                val output = budget.startRead(process.inputStream)
                val errors = budget.startRead(process.errorStream)
                while (!process.waitFor(50, TimeUnit.MILLISECONDS)) {
                    budget.check()
                    // Terminate promptly if one stream exceeded its bound.
                    if (output.isDone) budget.await(output)
                    if (errors.isDone) budget.await(errors)
                }
                return GlabOutput(process.exitValue(), budget.await(output), budget.await(errors))
            } finally {
                if (process.isAlive) {
                    process.descendants().use { descendants -> descendants.forEach { it.destroyForcibly() } }
                    process.destroyForcibly()
                }
                process.inputStream.close()
                process.errorStream.close()
            }
        }
    }
}
