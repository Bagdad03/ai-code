package com.openai.codex.jetbrains.terminal

import com.intellij.openapi.util.SystemInfo
import com.intellij.util.EnvironmentUtil
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

internal fun findSystemCodex(
    configuredPath: String,
    environment: Map<String, String> = EnvironmentUtil.getEnvironmentMap(),
    windows: Boolean = SystemInfo.isWindows,
): Path? {
    fun usable(path: Path): Boolean = Files.isRegularFile(path) && if (windows) {
        path.fileName.toString().substringAfterLast('.').lowercase() in setOf("exe", "cmd")
    } else Files.isExecutable(path)

    if (configuredPath.isNotBlank()) {
        return Path.of(configuredPath).takeIf { it.isAbsolute && usable(it) }?.normalize()
    }
    val names = if (windows) listOf("codex.exe", "codex.cmd") else listOf("codex")
    return pathDirectories(environment, windows)
        .flatMap { directory -> names.asSequence().map(directory::resolve) }
        .firstOrNull(::usable)?.normalize()
}

internal fun findNpmCommand(environment: Map<String, String> = EnvironmentUtil.getEnvironmentMap()): Path? =
    pathDirectories(environment, windows = true)
        .map { it.resolve("npm.cmd") }
        .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }

private fun pathDirectories(environment: Map<String, String>, windows: Boolean): Sequence<Path> {
    val path = environment.entries.firstOrNull { it.key.equals("PATH", ignoreCase = windows) }?.value.orEmpty()
    val entries = if (windows) {
        windowsPathEntries(path).map { it.removeSurrounding("\"") }
    } else {
        path.splitToSequence(File.pathSeparatorChar).map { it.trim('"') }
    }
    return entries.mapNotNull { runCatching { Path.of(it) }.getOrNull()?.takeIf(Path::isAbsolute) }
}

private fun windowsPathEntries(path: String): Sequence<String> = sequence {
    var start = 0
    var quoted = false
    for (index in path.indices) {
        when (path[index]) {
            '"' -> quoted = !quoted
            ';' -> if (!quoted) {
                yield(path.substring(start, index))
                start = index + 1
            }
        }
    }
    // An unmatched quote makes the rest of PATH ambiguous. Never search a partial directory.
    if (!quoted) yield(path.substring(start))
}
