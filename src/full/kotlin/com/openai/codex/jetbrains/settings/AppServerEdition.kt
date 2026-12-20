package com.openai.codex.jetbrains.settings

import com.intellij.util.system.OS
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.KnownFolders
import com.sun.jna.platform.win32.Shell32Util
import com.sun.jna.platform.win32.Win32Exception
import com.sun.jna.platform.win32.WinError
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.platform.win32.WinReg
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

internal data class AppServerSelection(val source: AppServerSource, val requiresBundled: Boolean)

internal fun hostRequiresBundledAppServer(
    environment: Map<String, String> = System.getenv(),
    windows: Boolean = OS.CURRENT == OS.Windows,
    windowsRequirementsFile: () -> Path = ::windowsSystemRequirementsFile,
): Boolean {
    if (environment.any { (key, value) ->
            value.isNotBlank() && (key.equals("AI_CODE_GITLAB_PROXY_URL", ignoreCase = true) ||
                key.equals("AI_CODE_GITLAB_PROXY_HOST", ignoreCase = true))
        }
    ) return true

    // An inaccessible policy source is not evidence that the host is unmanaged.
    return runCatching {
        if (windows) !Files.notExists(windowsRequirementsFile(), NOFOLLOW_LINKS)
        else sequenceOf("/etc/codex/requirements.toml", "/etc/codex/managed_config.toml")
            .any { !Files.notExists(Path.of(it), NOFOLLOW_LINKS) }
    }.getOrDefault(true)
}

private fun windowsSystemRequirementsFile(): Path {
    val policyPath = try {
        Advapi32Util.registryGetStringValue(
            WinReg.HKEY_LOCAL_MACHINE, "SOFTWARE\\Policies\\OpenAI\\Codex",
            "RequirementsPath", WinNT.KEY_WOW64_64KEY,
        )
    } catch (error: Win32Exception) {
        if (error.errorCode != WinError.ERROR_FILE_NOT_FOUND && error.errorCode != WinError.ERROR_PATH_NOT_FOUND) throw error
        null
    }
    if (policyPath != null) {
        return Path.of(policyPath).also { require(it.isAbsolute) }
    }
    val programData = try {
        Shell32Util.getKnownFolderPath(KnownFolders.FOLDERID_ProgramData)
    } catch (_: Win32Exception) {
        "C:\\ProgramData"
    }
    return Path.of(programData, "OpenAI", "Codex", "requirements.toml")
}

internal fun hasCachedManagedCloudPolicy(home: Path): Boolean {
    val cache = home.resolve("cloud-config-bundle-cache.json")
    return runCatching {
        if (Files.notExists(cache, NOFOLLOW_LINKS)) return false
        if (!Files.isRegularFile(cache, NOFOLLOW_LINKS)) return true
        val limit = 1024 * 1024
        val bytes = Files.newInputStream(cache, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
        if (bytes.size > limit) return true
        val bundle = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            .getValue("signed_payload").jsonObject.getValue("bundle").jsonObject
        // This is a conservative routing signal, not authorization or verification of cloud policy.
        listOf("requirements_toml", "config_toml").any { bucket ->
            bundle.getValue(bucket).jsonObject.getValue("enterprise_managed").jsonArray.isNotEmpty()
        }
    }.getOrDefault(true)
}
