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
    val path = environment.entries.firstOrNull { it.key.equals("PATH", ignoreCase = windows) }?.value.orEmpty()
    val names = if (windows) listOf("codex.exe", "codex.cmd") else listOf("codex")
    return path.split(if (windows) ';' else File.pathSeparatorChar).asSequence()
        .mapNotNull { runCatching { Path.of(it.trim('"')) }.getOrNull()?.takeIf(Path::isAbsolute) }
        .flatMap { directory -> names.asSequence().map(directory::resolve) }
        .firstOrNull(::usable)?.normalize()
}
